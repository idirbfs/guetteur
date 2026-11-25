package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.Simulation;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Jobs SIMULE (tests de charge, #127, #128) : aucun processus, aucune entrée-sortie. Deux modes, choisis par le payload :
 * <ul>
 *   <li><b>poll</b> (défaut) : aucun thread. Le run passe RUNNING par le chemin habituel ({@link #start}, regroupable
 *   par lot), puis chaque passe d'avancement l'interroge ({@link #poll}) : une fois {@code started_at + durée tirée}
 *   atteint, il réussit ou échoue (code 1). La précision de la fin est celle des passes (tick rapide, 2 s). Ces runs
 *   n'occupent pas de place d'exécution ({@link #occupeUnePlace}).</li>
 *   <li><b>thread</b> : le run occupe une place et un thread du pool ({@code scheduler.worker-threads}) pendant toute sa
 *   durée, comme SHELL : lancement par {@link #lancer} (relecture avant exécution, #93), runs en trop laissés PENDING
 *   (#92), conclusion de la seule tentative lancée. {@link #abort} interrompt l'attente.</li>
 * </ul>
 * Délai du job ({@code timeoutSeconds}) atteint avant la fin : échec code 124. Le tirage se recalcule depuis le run
 * (graine = id + tentative) : rien d'indispensable n'est gardé en mémoire.
 *
 * <p>Réservé aux environnements de test : actif seulement si {@code scheduler.simulation.enabled=true}. Sinon la
 * création d'un job SIMULE est refusée et un run existant échoue (« Aucun exécuteur disponible »).
 */
@Component
@ConditionalOnProperty(name = "scheduler.simulation.enabled", havingValue = "true")
public class SimuleExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SimuleExecutor.class);

    private final SchedulerProperties properties;
    private final ClockService clock;
    private final ExecutorService workers;
    /** Threads en attente (mode thread), pour {@link #abort} : run id -> thread. */
    private final Map<Long, Thread> enCours = new ConcurrentHashMap<>();

    /**
     * Fin des runs en mode poll par minuteur (#147) : à {@code début + durée tirée}, le run est conclu comme un vrai job
     * (sa propre transaction, puis réveil du moteur), sans attendre une passe d'avancement. Un seul fil pour tous les
     * minuteurs, aucun thread tenu par run. Le poll reste le filet (minuteurs perdus au redémarrage).
     */
    private final RunStateService etats;
    private final java.util.concurrent.ScheduledThreadPoolExecutor minuteur;
    private final Map<Long, java.util.concurrent.ScheduledFuture<?>> minuteurs = new ConcurrentHashMap<>();
    /**
     * Runs conclus par leur minuteur dont la fin attend encore dans la file des fins par lot (#159) : instant du dépôt. Le
     * poll ne les conclut pas une seconde fois pendant {@link #DEPOT_EN_COURS_MS} (deux CAS de fin sur la même ligne
     * s'attendaient l'un l'autre, 11 % de l'attente de PostgreSQL en charge, #165) ; au-delà, le poll redevient le filet.
     */
    private final Map<Long, Long> conclusParMinuteur = new ConcurrentHashMap<>();
    private static final long DEPOT_EN_COURS_MS = 5_000;

    public SimuleExecutor(RunStateService runState, VariableService variableService, SchedulerProperties properties,
                          ClockService clock) {
        super(runState, variableService);
        this.properties = properties;
        this.clock = clock;
        this.etats = runState;
        this.minuteur = new java.util.concurrent.ScheduledThreadPoolExecutor(Math.max(1, properties.getSimulation().getMinuteurs()), r -> {
            Thread t = new Thread(r, "simule-minuteur");
            t.setDaemon(true);
            return t;
        });
        this.minuteur.setRemoveOnCancelPolicy(true);
        int threads = Math.max(1, properties.getWorkerThreads());
        limiterAuxThreads(threads);
        this.workers = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "simule-executor");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    void arreter() {
        workers.shutdownNow();
        minuteur.shutdownNow();
    }

    @Override
    public JobType type() {
        return JobType.SIMULE;
    }

    @Override
    public boolean sondeParPoll() {
        return true; // mode poll ; les runs en mode thread sont ignorés par poll()
    }

    /** Seuls les runs en mode thread tiennent une place ; payload illisible = poll (le poll fera échouer le run). */
    @Override
    public boolean occupeUnePlace(Run run) {
        return mode(run) == Simulation.Mode.THREAD;
    }

    /** Un run en mode thread s'exécute dans cette JVM : perdu si elle s'arrête, réconcilié comme un run local (#143). */
    @Override
    public boolean executionLocale(Run run) {
        return occupeUnePlace(run);
    }

    /** Vrai tant qu'un thread attend pour ce run (tests, diagnostic). */
    public boolean estEnCours(Long runId) {
        return runId != null && enCours.containsKey(runId);
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.debug("Run {} : pas de démarrage (CAS perdu ou aucune place), simulation non lancée", run.getId());
            return;
        }
        if (mode(run) == Simulation.Mode.THREAD) {
            lancer(workers, run, () -> attendre(run));
            return;
        }
        // mode poll : fin à l'échéance par minuteur, comme un vrai job ; poll() reste le filet
        Instant debut = clock.now();
        int supposee = (run.getAttempt() == null ? 0 : run.getAttempt()) + 1; // start vient d'incrémenter la tentative
        try {
            Simulation.Parametres p = Simulation.lire(run.getJob().getTaskPayload());
            programmer(run, debut, echeanceMs(run, Simulation.tirer(p, run.getId(), supposee)));
        } catch (RuntimeException e) {
            // payload illisible ou minuteur arrêté : le poll conclura (ou fera échouer) le run
        }
    }

    /** Délai du job en millisecondes. */
    private long delaiMs(Run run) {
        return properties.timeoutDe(run.getJob().getTimeoutSeconds()) * 1000L;
    }

    /** Attente avant l'échéance d'une tentative : durée tirée, bornée par le délai du job. */
    private long echeanceMs(Run run, Simulation.Tirage tirage) {
        return Math.min(tirage.dureeMs(), delaiMs(run));
    }

    private void programmer(Run run, Instant debut, long dansMs) {
        if (run.getId() == null) {
            return;
        }
        minuteurs.put(run.getId(), minuteur.schedule(() -> echeance(run, debut), Math.max(0, dansMs),
                java.util.concurrent.TimeUnit.MILLISECONDS));
    }

    private void noterConcluParMinuteur(Long runId) {
        long maintenant = System.currentTimeMillis();
        if (conclusParMinuteur.size() > 10_000) { // runs jamais revus par le poll : purge des dépôts écrits depuis longtemps
            conclusParMinuteur.values().removeIf(t -> maintenant - t >= DEPOT_EN_COURS_MS);
        }
        conclusParMinuteur.put(runId, maintenant);
    }

    private void annulerMinuteur(Long runId) {
        java.util.concurrent.ScheduledFuture<?> f = runId == null ? null : minuteurs.remove(runId);
        if (f != null) {
            f.cancel(false);
        }
    }

    /** Vrai tant qu'un minuteur attend l'échéance de ce run (tests, diagnostic). */
    public boolean aUnMinuteur(Long runId) {
        return runId != null && minuteurs.containsKey(runId);
    }

    /**
     * Échéance d'un run en mode poll (fil du minuteur) : relit la tentative en cours (rien si le run n'est plus RUNNING ou
     * plus à cette instance), recalcule le tirage pour cette tentative (reprogramme si l'échéance n'est pas atteinte) et
     * conclut comme un vrai job : succès ou échec par le chemin habituel, délai du job dépassé = code 124. Ne lève jamais.
     */
    private void echeance(Run run, Instant debut) {
        minuteurs.remove(run.getId());
        try {
            Integer tentative = etats.tentativeLancable(run.getId());
            if (tentative == null) {
                return; // arrêté, réconcilié, déjà conclu par le poll ou repris par une autre instance
            }
            Simulation.Tirage tirage = Simulation.tirer(Simulation.lire(run.getJob().getTaskPayload()), run.getId(), tentative);
            long reste = echeanceMs(run, tirage) - java.time.Duration.between(debut, clock.now()).toMillis();
            if (reste > 5) {
                programmer(run, debut, reste); // tentative supposée au départ différente : échéance recalculée
                return;
            }
            if (tirage.dureeMs() > delaiMs(run)) {
                fail(run, 124, "Délai dépassé (" + delaiMs(run) / 1000 + " s) : durée simulée " + tirage.dureeMs() + " ms");
                return;
            }
            if (!tirage.echec()) {
                noterConcluParMinuteur(run.getId());
            }
            conclure(run, tirage, tentative);
        } catch (RuntimeException e) {
            LOG.warn("Run {} : échéance simulée en échec ({}), le poll conclura", run.getId(), e.getClass().getSimpleName());
        }
    }

    /** Mode poll, sans entrée-sortie : conclut le run si sa durée tirée (ou le délai du job) est écoulée. */
    @Override
    public boolean poll(Run run) {
        if (run.getId() == null || run.getStartedAt() == null) {
            return false;
        }
        Simulation.Parametres parametres;
        try {
            parametres = Simulation.lire(run.getJob().getTaskPayload());
        } catch (RuntimeException e) {
            fail(run, 400, e.getMessage());
            return true;
        }
        if (parametres.mode() == Simulation.Mode.THREAD) {
            return false; // conclu par son thread (perdu au redémarrage : la réconciliation des orphelins le conclut)
        }
        Long depose = conclusParMinuteur.get(run.getId());
        if (depose != null) {
            if (System.currentTimeMillis() - depose < DEPOT_EN_COURS_MS) {
                return false; // déjà conclu par le minuteur, fin en cours d'écriture
            }
            conclusParMinuteur.remove(run.getId());
        }
        int tentative = run.getAttempt() == null ? 0 : run.getAttempt();
        Simulation.Tirage tirage = Simulation.tirer(parametres, run.getId(), tentative);
        Instant maintenant = clock.now();
        int delai = properties.timeoutDe(run.getJob().getTimeoutSeconds());
        Instant fin = run.getStartedAt().plusMillis(tirage.dureeMs());
        Instant limite = run.getStartedAt().plusSeconds(delai);
        if (limite.isBefore(fin) && !maintenant.isBefore(limite)) {
            annulerMinuteur(run.getId());
            fail(run, 124, "Délai dépassé (" + delai + " s) : durée simulée " + tirage.dureeMs() + " ms");
            return true;
        }
        if (maintenant.isBefore(fin)) {
            return false;
        }
        annulerMinuteur(run.getId()); // le poll conclut le premier (filet) : le minuteur ne doit pas conclure à nouveau
        conclure(run, tirage, tentative);
        return true;
    }

    /** Mode thread : attend la durée tirée (bornée par le délai du job) sur le thread du pool, puis conclut. */
    private void attendre(Run run) {
        Simulation.Parametres parametres = Simulation.lire(run.getJob().getTaskPayload());
        Integer lancee = tentativeLancee(run); // relue en base par lancer() : même graine qu'en mode poll
        int tentative = lancee == null ? 0 : lancee;
        Simulation.Tirage tirage = Simulation.tirer(parametres, run.getId(), tentative);
        long delaiMs = properties.timeoutDe(run.getJob().getTimeoutSeconds()) * 1000L;
        enCours.put(run.getId(), Thread.currentThread());
        try {
            Thread.sleep(Math.min(tirage.dureeMs(), delaiMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.debug("Run {} : attente simulée interrompue (abort ou arrêt)", run.getId());
            return; // abort : le statut est déjà fixé par l'opérateur, rien à conclure
        } finally {
            enCours.remove(run.getId());
        }
        if (tirage.dureeMs() > delaiMs) {
            fail(run, 124, "Délai dépassé (" + delaiMs / 1000 + " s) : durée simulée " + tirage.dureeMs() + " ms");
            return;
        }
        conclure(run, tirage, tentative);
    }

    private void conclure(Run run, Simulation.Tirage tirage, int tentative) {
        if (tirage.echec()) {
            fail(run, 1, "Échec simulé (durée " + tirage.dureeMs() + " ms, tentative " + tentative + ")");
        } else {
            succeed(run, 0, null, "Succès simulé (durée " + tirage.dureeMs() + " ms, tentative " + tentative + ")");
        }
    }

    /** Mode thread : interrompt l'attente. Mode poll : annule le minuteur (plus aucun poll ne conclura le run). */
    @Override
    public boolean abort(Run run) {
        if (run.getId() == null) {
            return false;
        }
        java.util.concurrent.ScheduledFuture<?> f = minuteurs.remove(run.getId());
        if (f != null) {
            f.cancel(false);
            return true;
        }
        boolean[] interrompu = {false};
        // atomique avec le remove() de fin d'attente : jamais d'interruption d'un thread passé à un autre run
        enCours.computeIfPresent(run.getId(), (id, t) -> {
            t.interrupt();
            interrompu[0] = true;
            return t;
        });
        return interrompu[0];
    }

    private static Simulation.Mode mode(Run run) {
        try {
            return Simulation.lire(run.getJob().getTaskPayload()).mode();
        } catch (RuntimeException e) {
            return Simulation.Mode.POLL;
        }
    }
}
