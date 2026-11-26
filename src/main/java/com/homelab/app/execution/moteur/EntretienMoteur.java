package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Echeance;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.RefRun;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Entretien du moteur Redis (lot 6) : battement de la réplique, échéances de suivi des runs, réconciliation des runs
 * orphelins (réplique morte) et remise en file des runs démarrés mais jamais lancés. Appelé au début de chaque cycle du
 * {@link MoteurRedis} ; le battement a aussi son fil dédié ({@link #demarrerBattement}).
 *
 * <p>Jamais de fausse orpheline : seuls les runs d'une instance sans battement sont échoués, et seulement ceux qui tiennent
 * un thread de cette JVM. Les types AGENT (attente sans fin), K8S_JOB et SUB_CHAIN (sondés) ne sont jamais réconciliés ici.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class EntretienMoteur {

    private static final Logger log = LoggerFactory.getLogger(EntretienMoteur.class);

    /** Types qu'aucune règle de réconciliation ne touche (attente sans fin, ou suivi par poll). */
    private static final Set<JobType> JAMAIS_RECONCILIES = EnumSet.of(JobType.AGENT, JobType.K8S_JOB, JobType.SUB_CHAIN);
    static final String VERROU_ORPHELINS = "orphelins";
    private static final long VERROU_TTL_MS = 30_000;
    private static final int ECHEANCES_PAR_PASSE = 2000;
    /** Délai (ms) avant de retraiter une échéance dont le traitement a échoué. */
    static final long REINSCRIPTION_APRES_ECHEC_MS = 5_000;

    private final MagasinExecutions magasin;
    private final SourceConfiguration source;
    private final Map<JobType, RunExecutor> executeurs = new EnumMap<>(JobType.class);
    private final GardeRedis garde;
    private final ClockService clock;
    private final SchedulerProperties proprietes;
    private final MeterRegistry registry;
    private final String instance;
    /** Runs démarrés dont le lancement a échoué et la remise en file aussi : remise retentée à chaque cycle. */
    private final Set<RefRun> aRemettre = ConcurrentHashMap.newKeySet();
    private volatile Instant dernierBattement;
    /** Dernier balayage de chaque shard (une seule case sans sharding). */
    private final java.util.concurrent.atomic.AtomicReferenceArray<Instant> dernierBalayage;
    /** Dernier départ de parcours de réévaluation de chaque shard (nul = pas encore armé). */
    private final java.util.concurrent.atomic.AtomicReferenceArray<Instant> dernierParcours;
    /** Curseur du parcours en cours de chaque shard ({@code "0"} = aucun parcours en cours). */
    private final java.util.concurrent.atomic.AtomicReferenceArray<String> curseurs;
    private ScheduledExecutorService fil;

    @Autowired
    public EntretienMoteur(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                           GardeRedis garde, ClockService clock, SchedulerProperties proprietes, MeterRegistry registry,
                           LeaseService lease) {
        this(magasin, source, executeurs, garde, clock, proprietes, registry, lease.instanceId());
    }

    public EntretienMoteur(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                           GardeRedis garde, ClockService clock, SchedulerProperties proprietes, MeterRegistry registry,
                           String instance) {
        this.magasin = magasin;
        this.source = source;
        executeurs.forEach(e -> this.executeurs.put(e.type(), e));
        this.garde = garde;
        this.clock = clock;
        this.proprietes = proprietes;
        this.registry = registry;
        this.instance = instance;
        int shards = Math.max(1, magasin.nombreDeShards());
        this.dernierBalayage = new java.util.concurrent.atomic.AtomicReferenceArray<>(shards);
        this.dernierParcours = new java.util.concurrent.atomic.AtomicReferenceArray<>(shards);
        this.curseurs = new java.util.concurrent.atomic.AtomicReferenceArray<>(shards);
    }

    /** Verrou d'entretien d'un shard : le nom d'avant sans sharding, suffixé du shard sinon. */
    String verrouOrphelins(int shard) {
        return magasin.nombreDeShards() > 1 ? VERROU_ORPHELINS + "-" + shard : VERROU_ORPHELINS;
    }

    /** Magasin des files globales du shard (le magasin lui-même sans sharding). */
    private MagasinExecutions deShard(int shard) {
        return magasin.nombreDeShards() <= 1 ? magasin : magasin.pourShard(shard);
    }

    /** Fil dédié au battement (une réplique chargée ne doit pas paraître morte) ; arrêté par {@link #arreter}. */
    public synchronized void demarrerBattement() {
        if (fil != null) {
            return;
        }
        long periodeMs = Math.max(100, proprietes.getMoteur().getInstanceTtlS() * 1000L / 3);
        fil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "moteur-redis-battement");
            t.setDaemon(true);
            return t;
        });
        fil.scheduleAtFixedRate(() -> {
            try {
                battre();
            } catch (RuntimeException e) {
                log.warn("Battement d'instance en échec : {}", e.toString());
            }
        }, 0, periodeMs, TimeUnit.MILLISECONDS);
    }

    public synchronized void arreter() {
        if (fil != null) {
            fil.shutdownNow();
            fil = null;
        }
    }

    private void battre() {
        Instant maintenant = clock.now();
        magasin.battreInstance(instance, proprietes.getMoteur().getInstanceTtlS(), maintenant);
        dernierBattement = maintenant;
    }

    /** Bat si le dernier battement a plus de {@code ttl / 3} : une réplique n'a jamais un run RUNNING sans clé de vie. */
    void assurerBattement() {
        Instant dernier = dernierBattement;
        if (dernier == null || Duration.between(dernier, clock.now()).toMillis() >= proprietes.getMoteur().getInstanceTtlS() * 1000L / 3) {
            try {
                battre();
            } catch (RuntimeException e) {
                // battement partiel ou en échec : rejoué au cycle suivant, jamais bloquant pour la prise des shards sains
                log.warn("Battement d'instance en échec ({}), rejoué au cycle suivant", e.toString());
            }
        }
    }

    /** Entretien de tous les shards (sans sharding : le seul). */
    public void entretenir() {
        for (int i = 0; i < dernierBalayage.length(); i++) {
            entretenir(i);
        }
    }

    /**
     * Début de cycle d'un shard : battement, remises échouées, puis (toutes les {@code orphelins-ms}, par shard) orphelins et
     * échéances de CE shard.
     */
    public void entretenir(int shard) {
        assurerBattement();
        remettreLesPrisesEchouees();
        Instant maintenant = clock.now();
        Instant dernier = dernierBalayage.get(shard);
        if (dernier != null && Duration.between(dernier, maintenant).toMillis() < proprietes.getMoteur().getOrphelinsMs()) {
            return;
        }
        dernierBalayage.set(shard, maintenant);
        try {
            traiterEcheances(shard, maintenant);
        } catch (RuntimeException e) {
            log.error("Échéances de suivi des runs en échec : {}", e.toString());
        }
        try {
            balayerOrphelins(shard, maintenant);
        } catch (RuntimeException e) {
            log.error("Balayage des orphelins en échec : {}", e.toString());
        }
        try {
            reevaluerActives(shard, maintenant);
        } catch (RuntimeException e) {
            log.error("Réévaluation de sécurité en échec : {}", e.toString());
        }
    }

    // ---- Filet 1 : réévaluation de sécurité

    /**
     * Retire d'abord les productions fantômes de la page (index actif sans hash de production : {@code production_fantome}),
     * puis réinscrit, parmi les productions à évaluer, les productions actives du shard qui en sont ABSENTES (jamais un signal
     * existant touché, jamais une production terminée ressuscitée), au plus {@code reevaluation-lot} par appel. Un parcours démarre au plus toutes les
     * {@code reevaluation-securite-s} (le premier appel arme seulement le minuteur) ; tant que le curseur n'est pas revenu à
     * {@code "0"}, chaque appel poursuit le parcours sans attendre. Le magasin peut rendre un identifiant deux fois ou en
     * perdre pendant le parcours : sans conséquence, la réinscription est idempotente.
     */
    void reevaluerActives(int shard, Instant maintenant) {
        String curseur = curseurs.get(shard);
        boolean enCours = curseur != null && !"0".equals(curseur);
        if (!enCours) {
            Instant dernier = dernierParcours.get(shard);
            if (dernier == null) {
                dernierParcours.set(shard, maintenant);
                return;
            }
            if (Duration.between(dernier, maintenant).toSeconds() < proprietes.getMoteur().getReevaluationSecuriteS()) {
                return;
            }
            dernierParcours.set(shard, maintenant);
            curseur = "0";
        }
        MagasinExecutions m = deShard(shard);
        int lot = proprietes.getMoteur().getReevaluationLot();
        int traitees = 0;
        try {
            do {
                com.homelab.app.execution.PageProductions page = m.productionsActives(curseur, lot - traitees);
                // production fantôme : indexée active mais sans hash (perte de données) ; retirée des index, jamais réévaluée
                List<Long> fantomes = m.retirerFantomes(page.ids());
                for (int i = 0; i < fantomes.size(); i++) {
                    compter("production_fantome");
                    log.warn("Production {} fantôme (hash perdu) : retirée des index actifs", fantomes.get(i));
                }
                List<Long> saines = fantomes.isEmpty() ? page.ids() : page.ids().stream().filter(id -> !fantomes.contains(id)).toList();
                // filet 2, pour TOUTE production de la page : runs RUNNING d'une instance morte (index par instance perdu)
                Map<String, Boolean> vivantes = new HashMap<>();
                for (long id : saines) {
                    try {
                        reprendreRunsDInstanceMorte(m, id, maintenant, vivantes);
                    } catch (RuntimeException e) {
                        log.warn("Production {} : reprise des runs d'instance morte en échec ({})", id, e.toString());
                    }
                }
                // seules les productions actives ABSENTES de la file sont réinscrites (signal perdu), et comptées
                for (long perdue : m.reinscrireAbsentes(saines, maintenant)) {
                    reevaluerProduction(perdue);
                }
                traitees += page.ids().size();
                curseur = page.curseur();
            } while (!"0".equals(curseur) && traitees < lot);
        } finally {
            curseurs.set(shard, curseur);
        }
    }

    /** Ne fait que compter ({@code reevaluation_periodique}) : la réinscription est déjà faite, atomiquement, par le magasin. */
    private void reevaluerProduction(long productionId) {
        compter("reevaluation_periodique");
    }

    /**
     * Reprend les runs RUNNING d'une instance ni courante ni vivante, même absents de l'index par instance : le run est
     * échoué sur-le-champ par la garde, retries appliqués (compteur {@code instance_morte}), qu'il tienne un thread de la JVM
     * morte ou soit sondé : l'instance qui l'a pris est perdue dans les deux cas. AGENT, K8S_JOB et SUB_CHAIN ne sont jamais touchés. {@code vivantes} mémorise la vie de
     * chaque instance sur la page (un seul appel par instance).
     */
    private void reprendreRunsDInstanceMorte(MagasinExecutions m, long productionId, Instant maintenant,
                                             Map<String, Boolean> vivantes) {
        for (EtatRun run : m.runs(productionId)) {
            String morte = run.instance();
            if (run.statut() != RunStatus.RUNNING || morte == null || morte.isEmpty() || morte.equals(instance)
                    || JAMAIS_RECONCILIES.contains(run.type()) || !executeurs.containsKey(run.type())
                    || vivantes.computeIfAbsent(morte, i -> m.instanceVivante(i, maintenant))) {
                continue;
            }
            // tient un thread de la JVM morte ou sondé : l'instance qui l'a pris est perdue, échec avec retries dans les deux cas
            if (garde.echouer(run.id(), run.tentative(), 500,
                    "Réconcilié : l'instance " + morte + " s'est arrêtée pendant l'exécution")) {
                compter("instance_morte");
                log.warn("Run {} : instance {} arrêtée -> échec (retries appliqués)", run.id(), morte);
            }
        }
    }

    // ---- Run démarré jamais lancé

    /** Signale un run démarré (RUNNING) que cette instance n'a pas pu lancer ni remettre en file : remise retentée à chaque cycle. */
    void aRemettre(long productionId, long runId) {
        aRemettre.add(new RefRun(productionId, runId));
    }

    private void remettreLesPrisesEchouees() {
        for (RefRun ref : List.copyOf(aRemettre)) {
            try {
                // vrai ou faux : réponse du magasin, il n'y a plus rien à retenter (faux = déjà conclu ou à une autre instance)
                magasin.remettreEnFile(ref.productionId(), ref.runId(), instance, clock.now());
                aRemettre.remove(ref);
            } catch (RuntimeException e) {
                log.warn("Run {} : remise en file toujours impossible ({})", ref.runId(), e.toString());
            }
        }
    }

    // ---- Échéances de suivi

    /** Minutes sans fin au bout desquelles un run démarré est considéré perdu (même seuil que {@code reconcileOrphans}). */
    long minutesAvantPerte(long jobId) {
        return Math.max(proprietes.getMaxReconciliationMinutes(),
                proprietes.timeoutDe(source.timeoutSecondes(jobId)) / 60 + 5L);
    }

    /** Inscrit, en un seul appel, l'échéance de perte de chaque run démarré (hors types jamais réconciliés). */
    void suivre(List<EtatRun> demarres) {
        Map<String, Instant> echeances = new HashMap<>();
        for (EtatRun r : demarres) {
            if (JAMAIS_RECONCILIES.contains(r.type()) || r.debut() == null) {
                continue;
            }
            echeances.put(Echeance.timeout(r.productionId(), r.id(), r.tentative()),
                    r.debut().plus(Duration.ofMinutes(minutesAvantPerte(r.jobId()))));
        }
        if (!echeances.isEmpty()) {
            magasin.programmerEcheances(echeances);
        }
    }

    void traiterEcheances(Instant maintenant) {
        for (int i = 0; i < dernierBalayage.length(); i++) {
            traiterEcheances(i, maintenant);
        }
    }

    void traiterEcheances(int shard, Instant maintenant) {
        for (String membre : deShard(shard).retirerEcheancesDues(maintenant, ECHEANCES_PAR_PASSE)) {
            Echeance e = Echeance.lire(membre);
            if (e == null) {
                continue;
            }
            try {
                if (Echeance.TIMEOUT.equals(e.type())) {
                    traiterTimeout(e);
                }
            } catch (RuntimeException ex) {
                log.error("Échéance {} : traitement en échec ({}), reprise dans {} s", membre, ex.toString(),
                        REINSCRIPTION_APRES_ECHEC_MS / 1000);
                try {
                    magasin.programmerEcheances(Map.of(membre, maintenant.plusMillis(REINSCRIPTION_APRES_ECHEC_MS)));
                } catch (RuntimeException ignore) {
                    // magasin injoignable : le run sera pris par le balayage des orphelins ou une prochaine fin
                }
            }
        }
    }

    private void traiterTimeout(Echeance e) {
        Optional<EtatRun> lu = magasin.run(e.production(), e.run());
        if (lu.isEmpty()) {
            return;
        }
        EtatRun run = lu.get();
        if (run.statut() != RunStatus.RUNNING || run.tentative() != e.tentative() || JAMAIS_RECONCILIES.contains(run.type())) {
            return; // tentative périmée, run conclu ou type jamais réconcilié
        }
        long minutes = minutesAvantPerte(run.jobId());
        if (garde.echouer(run.id(), run.tentative(), 500, "Réconcilié : exécution perdue, aucune fin après " + minutes + " min")) {
            compter("timeout");
            log.warn("Run {} : aucune fin après {} min -> échec (retries appliqués)", run.id(), minutes);
        }
    }

    // ---- Orphelins

    void balayerOrphelins(Instant maintenant) {
        for (int i = 0; i < dernierBalayage.length(); i++) {
            balayerOrphelins(i, maintenant);
        }
    }

    /** Balaie les orphelins d'un shard sous le verrou de ce shard (pris sur l'instance Redis du shard). */
    void balayerOrphelins(int shard, Instant maintenant) {
        MagasinExecutions m = deShard(shard);
        String verrou = verrouOrphelins(shard);
        if (!m.prendreVerrou(verrou, instance, VERROU_TTL_MS)) {
            return; // une autre réplique balaie
        }
        try {
            for (String morte : m.instancesAvecRunsEnCours()) {
                if (morte.equals(instance) || m.instanceVivante(morte, maintenant)) {
                    continue;
                }
                for (RefRun ref : m.runsEnCours(morte)) {
                    reconcilier(m, morte, ref);
                }
            }
        } finally {
            m.rendreVerrou(verrou, instance);
        }
    }

    private void reconcilier(MagasinExecutions m, String morte, RefRun ref) {
        Optional<EtatRun> lu = magasin.run(ref.productionId(), ref.runId());
        if (lu.isEmpty() || lu.get().statut() != RunStatus.RUNNING || !morte.equals(lu.get().instance())) {
            m.retirerDeLIndex(morte, ref); // membre périmé
            return;
        }
        EtatRun run = lu.get();
        if (!tientUnThread(run)) {
            return;
        }
        if (garde.echouer(run.id(), run.tentative(), 500,
                "Réconcilié : l'instance " + morte + " s'est arrêtée pendant l'exécution")) {
            compter("instance_morte");
            log.warn("Run {} ORPHELIN : instance {} arrêtée -> échec (retries appliqués)", run.id(), morte);
        }
    }

    /** Vrai si le run s'exécute dans la JVM qui l'a lancé (perdu avec elle) : exécuteur ni sondé ni à remise externe, ou exécution locale. */
    private boolean tientUnThread(EtatRun run) {
        RunExecutor e = executeurs.get(run.type());
        if (e == null || JAMAIS_RECONCILIES.contains(run.type())) {
            return false;
        }
        if (!e.sondeParPoll() && !e.remiseExterne()) {
            return true;
        }
        return magasin.production(run.productionId())
                .map(p -> e.executionLocale(source.construireRun(p, run))).orElse(false);
    }

    private void compter(String motif) {
        Counter.builder("scheduler_moteur_orphelins_total")
                .description("Runs réconciliés par le moteur Redis (instance arrêtée ou aucune fin avant le seuil)")
                .tags("motif", motif).register(registry).increment();
    }
}
