package com.homelab.app.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.AgentOrdreEnAttente;
import com.homelab.app.repository.AgentOrdreEnAttenteRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunStateService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Remise des runs {@code AGENT} aux agents connectés à CETTE réplique (spec §5.1, §7.1), sans double exécution.
 *
 * <p>Principe : la base est la seule vérité. Un run prêt reste {@code PENDING} jusqu'à sa remise ; la remise est le
 * CAS {@code PENDING → RUNNING} de {@link RunStateService#remettreAgent} (qui pose un {@code lancementId} neuf et fige
 * l'agent sur le run), commité AVANT l'envoi du {@code LANCER}. C'est le seul passage : un CAS perdu (autre fil, autre
 * réplique, run annulé) n'envoie rien. Deux remises concurrentes du même run envoient donc au plus un {@code LANCER},
 * et un run déjà {@code RUNNING} ne reçoit jamais de nouveau {@code lancementId}.
 *
 * <p>Un {@code LANCER} dont l'envoi échoue laisse le run {@code RUNNING} sans {@code RECU} ; il est renvoyé tel quel
 * (même {@code lancementId}, que le journal de l'agent rend idempotent) par {@link #renvoyerNonRecus}, seulement
 * {@code scheduler.agents.renvoi-secondes} (60 s) après la remise et seulement si l'agent ne le cite pas parmi ses
 * lancements connus. Le moteur ne passe jamais un run {@code AGENT} en échec pour cause de silence (§7.2).
 *
 * <p>Déclencheurs : {@link #signaler} (run prêt vu par le moteur, reprise d'un agent suspendu), le {@code BONJOUR}
 * ({@link AgentRegistry}), et une relecture « filet » toutes les {@code scheduler.agents.relecture-ms} (5 s) de tous
 * les agents connectés ici ({@link #relire}). Les signaux s'exécutent sur un petit pool {@code agents-remise-N}
 * ({@code scheduler.agents.remise-threads}) : des agents différents sont remis en parallèle, mais une seule remise
 * à la fois PAR agent (verrou par agent : ordre des runs et décompte des places conservés) ; la relecture a son propre
 * fil {@code agents-relecture}.
 *
 * <p>Les variables du {@code LANCER} peuvent contenir des secrets : jamais journalisées (seul le nombre apparaît dans
 * {@link MessageAgent.Lancer#toString()}).
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RemiseDesRuns {

    private static final Logger log = LoggerFactory.getLogger(RemiseDesRuns.class);

    /** Taille d'un paquet de remise (un CAS groupé, un commit). */
    static final int TAILLE_LOT = 50;

    /** Variables prédéfinies ajoutées au {@code LANCER} (en plus de celles de {@link VariableService#resolve}). */
    public static final String VAR_RUN_ID = "APP0000_RUN_ID";
    public static final String VAR_JOB = "APP0000_JOB";
    public static final String VAR_CHAINE = "APP0000_CHAINE";
    public static final String VAR_DATE_PRODUCTION = "APP0000_DATE_PRODUCTION";

    private final AgentRegistry registre;
    private final AgentRepository agents;
    private final RunRepository runs;
    private final AgentOrdreEnAttenteRepository ordres;
    private final RunStateService runState;
    private final VariableService variables;
    private final ClockService horloge;
    private final ObjectMapper json;
    private final SchedulerProperties.Agents proprietes;
    /** Délai d'un job sans {@code timeoutSeconds} ({@code scheduler.timeout-defaut-secondes}). */
    private final int timeoutDefautSecondes;
    private final MetriquesRemise metriques;
    private final CacheLancers cache;
    /** Runs AGENT du magasin (mode redis seulement) : remise, renvoi et arrêts lisent le magasin, plus la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;

    /** Agents dont une remise est demandée et pas encore commencée (réveils coalescés). */
    private final Map<Long, String> signales = new ConcurrentHashMap<>();
    /** Un verrou par agent : une seule remise à la fois pour un même agent (ordre et décompte des places). */
    private final Map<Long, java.util.concurrent.locks.ReentrantLock> verrous = new ConcurrentHashMap<>();
    /** Créneaux anticipés échus dont la remise « à l'heure » est demandée, par agent (consommés par la prochaine remise). */
    private final Map<Long, Set<Instant>> creneauxDus = new ConcurrentHashMap<>();
    /** Runs dont le réveil par événement est demandé et pas encore traité (coalescés). */
    private final Set<Long> runsSignales = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean lecturePlanifiee = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile ScheduledExecutorService fil;
    /** Pool de remise des signaux (agents en parallèle). */
    private volatile java.util.concurrent.ExecutorService pool;

    public RemiseDesRuns(AgentRegistry registre, AgentRepository agents, RunRepository runs,
                         AgentOrdreEnAttenteRepository ordres, RunStateService runState,
                         VariableService variables, ClockService horloge, ObjectMapper json,
                         SchedulerProperties proprietes, MetriquesRemise metriques, CacheLancers cache) {
        this.registre = registre;
        this.agents = agents;
        this.runs = runs;
        this.ordres = ordres;
        this.runState = runState;
        this.variables = variables;
        this.horloge = horloge;
        this.json = json;
        this.proprietes = proprietes.getAgents();
        this.timeoutDefautSecondes = proprietes.getTimeoutDefautSecondes();
        this.metriques = metriques;
        this.cache = cache;
    }

    // ------------------------------------------------------------------ réveil

    /**
     * Demande une remise pour cet agent, exécutée sur le pool {@code agents-remise-N} ; ne bloque pas et ne fait aucune
     * requête. Les demandes répétées avant le début de la remise n'en font qu'une ; une demande arrivée pendant une
     * remise en déclenche une nouvelle (aucun réveil perdu).
     */
    public void signaler(Long agentId) {
        planifier(agentId, MetriquesRemise.SIGNAL_AGENT);
    }

    /**
     * Réveil local à l'instant d'un créneau anticipé : la remise de cet agent prend, en plus des runs {@code PENDING}, les
     * étapes de tête {@code WAITING} de ce créneau (voir {@link #remettreRuns}). Ne fait aucune requête sur l'appelant.
     */
    public void signalerALHeure(Long agentId, Instant creneau) {
        if (agentId == null || creneau == null) {
            return;
        }
        creneauxDus.computeIfAbsent(agentId, k -> ConcurrentHashMap.newKeySet()).add(creneau);
        planifier(agentId, MetriquesRemise.A_L_HEURE);
    }

    /**
     * Une demande par agent en attente au plus (coalescence). La demande est retirée quand la remise COMMENCE, sous le
     * verrou de l'agent : un signal arrivé pendant une remise en déclenche une nouvelle (aucun réveil perdu), et au plus
     * une tâche attend le verrou par agent, donc le pool n'est jamais accaparé par un seul agent.
     */
    private void planifier(Long agentId, String declencheur) {
        if (agentId == null || pool == null || signales.putIfAbsent(agentId, declencheur) != null) {
            return;
        }
        try {
            pool.execute(() -> {
                java.util.concurrent.locks.ReentrantLock verrou = verrous.computeIfAbsent(agentId,
                        k -> new java.util.concurrent.locks.ReentrantLock());
                verrou.lock();
                try {
                    String origine = signales.remove(agentId);
                    remettre(agentId, origine != null ? origine : declencheur);
                } catch (RuntimeException e) {
                    log.warn("Remise des runs de l'agent {} en échec ({}) : la relecture reprendra", agentId,
                            e.getClass().getSimpleName());
                } finally {
                    verrou.unlock();
                }
            });
        } catch (RejectedExecutionException e) {
            signales.remove(agentId); // arrêt en cours
        }
    }

    /**
     * Un run vient de passer {@code PENDING} (événement temps réel, local ou lu dans l'outbox d'une autre réplique).
     * Ne fait rien sur le thread appelant (thread de diffusion ou lecteur d'outbox) : la recherche de l'agent du job
     * est faite sur le pool {@code agents-remise-N}, puis, si cet agent est connecté ici, la remise le concerne. Les
     * demandes répétées pour un même run sont coalescées ; les runs signalés sont lus par paquets (une requête pour
     * 500 runs, #147), sur le fil de remise.
     */
    public void signalerRun(Long runId) {
        if (runId == null || pool == null) {
            return;
        }
        if (registre.nombre() == 0) {
            metriques.signalRunIgnore(MetriquesRemise.AUCUN_AGENT_ICI); // aucune requête
            return;
        }
        if (!runsSignales.add(runId)) {
            metriques.signalRunIgnore(MetriquesRemise.COALESCE);
            return;
        }
        planifierLecture();
    }

    /** Une seule tâche de lecture à la fois : elle draine tous les runs signalés, par paquets (#147). */
    private void planifierLecture() {
        if (!lecturePlanifiee.compareAndSet(false, true)) {
            return; // la tâche en cours (ou planifiée) prendra ce run
        }
        try {
            pool.execute(this::lireLesRunsSignales);
        } catch (RejectedExecutionException e) {
            lecturePlanifiee.set(false);
            runsSignales.clear(); // arrêt en cours
            metriques.signalRunIgnore(MetriquesRemise.ARRET);
        }
    }

    /**
     * Agent du job de chaque run signalé, en une requête par paquet de 500 au lieu d'une par run (#147 : 2 requêtes par run
     * à 200 000 jobs dès qu'un agent est connecté). Même décision qu'avant pour chaque run.
     */
    private void lireLesRunsSignales() {
        try {
            while (true) {
                List<Long> paquet = new java.util.ArrayList<>();
                java.util.Iterator<Long> it = runsSignales.iterator();
                while (it.hasNext() && paquet.size() < 500) {
                    paquet.add(it.next());
                    it.remove();
                }
                if (paquet.isEmpty()) {
                    return;
                }
                try {
                    Map<Long, Long> agents = new java.util.HashMap<>();
                    for (Object[] l : runs.agentsDesJobsDesRuns(paquet)) {
                        agents.put((Long) l[0], (Long) l[1]);
                    }
                    for (Long runId : paquet) {
                        Long agentId = agents.get(runId);
                        if (agentId == null) {
                            metriques.signalRunIgnore(MetriquesRemise.PAS_AGENT);
                        } else if (!registre.estConnecteIci(agentId)) {
                            metriques.signalRunIgnore(MetriquesRemise.AGENT_AILLEURS);
                        } else {
                            planifier(agentId, MetriquesRemise.SIGNAL_RUN);
                        }
                    }
                } catch (RuntimeException e) {
                    log.warn("Réveil de la remise pour {} runs en échec ({}) : la relecture reprendra", paquet.size(),
                            e.getClass().getSimpleName());
                }
            }
        } finally {
            lecturePlanifiee.set(false);
            if (!runsSignales.isEmpty()) {
                planifierLecture(); // signalé entre la fin du drainage et la remise à faux
            }
        }
    }

    /** Reprise d'un agent suspendu : ses runs prêts lui sont remis sans attendre la relecture. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surSuspension(AgentSuspensionChangee e) {
        if (!e.suspendu()) {
            signaler(e.agentId());
        }
    }

    // ------------------------------------------------------------------ remise

    /**
     * Remet à l'agent ses runs prêts, s'il est connecté ici et non suspendu (relu en base), dans la limite de ses places
     * ({@code runs_max} − runs {@code RUNNING} figés sur lui, relus en base). Pour chaque run : {@code lancementId} neuf,
     * CAS {@link RunStateService#remettreAgent} (perdu ⇒ run suivant, rien n'est envoyé), puis {@code LANCER}. Un envoi
     * en échec laisse le run {@code RUNNING} : il sera renvoyé par {@link #renvoyerNonRecus}.
     *
     * @return nombre de {@code LANCER} envoyés
     */
    public int remettre(Long agentId) {
        return remettre(agentId, MetriquesRemise.SIGNAL_AGENT);
    }

    /** {@link #remettre(Long)} en indiquant l'origine de la demande (étiquette des métriques et du journal). */
    int remettre(Long agentId, String declencheur) {
        java.util.concurrent.locks.ReentrantLock verrou = verrous.computeIfAbsent(agentId,
                k -> new java.util.concurrent.locks.ReentrantLock());
        verrou.lock(); // une seule remise à la fois pour cet agent (réentrant : déjà tenu par la tâche du pool)
        try {
            return remettreSousVerrou(agentId, declencheur);
        } finally {
            verrou.unlock();
        }
    }

    private int remettreSousVerrou(Long agentId, String declencheur) {
        metriques.remiseDeclenchee(declencheur);
        dernieresDurees.set(new long[5]);
        int envoyes = remettreRuns(agentId);
        long[] d = dernieresDurees.get();
        int alHeure = (int) d[3];
        metriques.runsRemis(declencheur, envoyes - Math.min(alHeure, envoyes));
        if (alHeure > 0) {
            metriques.runsRemis(MetriquesRemise.A_L_HEURE, Math.min(alHeure, envoyes));
        }
        if (envoyes > 0) {
            log.info("Remise de {} runs à l'agent {} (déclencheur {}, préparation {} ms, CAS {} ms, envoi {} ms,"
                            + " dont {} à l'heure, {} LANCER pris dans le cache)",
                    envoyes, agentId, declencheur, d[0] / 1_000_000, d[1] / 1_000_000, d[2] / 1_000_000, alHeure, d[4]);
        }
        return envoyes;
    }

    /** Verrou de remise d'un agent (une seule remise à la fois pour lui) ; exposé pour les tests de parallélisme. */
    public java.util.concurrent.locks.Lock verrouDeLAgent(Long agentId) {
        return verrous.computeIfAbsent(agentId, k -> new java.util.concurrent.locks.ReentrantLock());
    }

    /** Durées (ns) de la dernière remise du fil appelant (préparation, CAS, envoi), puis runs pris à l'heure et LANCER pris dans le cache. */
    private final ThreadLocal<long[]> dernieresDurees = ThreadLocal.withInitial(() -> new long[5]);

    private int remettreRuns(Long agentId) {
        long prepNs = 0;
        long casNs = 0;
        long envoiNs = 0;
        if (!registre.estConnecteIci(agentId)) {
            return 0;
        }
        Optional<Agent> lu = agents.findById(agentId);
        if (lu.isEmpty() || lu.get().isSuspendu()) {
            return 0;
        }
        if (redis != null) {
            return remettreRunsMagasin(agentId, lu.get());
        }
        long places = lu.get().getRunsMax() - runs.compterRunningDeLAgent(agentId);
        if (places <= 0) {
            return 0;
        }
        // créneaux anticipés échus à remettre « à l'heure » (réveil local) : consommés ici, sous le verrou de l'agent
        Set<Instant> creneaux = creneauxDus.remove(agentId);
        Instant maintenant = horloge.now();
        List<Run> prets = new ArrayList<>(runs.pendingsPourAgent(agentId, maintenant));
        Set<Long> aLHeure = new java.util.HashSet<>();
        if (creneaux != null && !creneaux.isEmpty()) {
            // étapes de tête WAITING d'une production échue (créneau atteint) : mêmes critères que le CAS SQL, qui reste le juge
            for (Instant creneau : creneaux) {
                for (Run run : runs.tetesDuesPourAgents(List.of(agentId), creneau, maintenant)) {
                    prets.add(run);
                    aLHeure.add(run.getId());
                }
            }
            prets.sort(java.util.Comparator.comparing(Run::getId));
        }
        if (prets.size() > places) {
            prets = new ArrayList<>(prets.subList(0, (int) places));
        }
        // pipeline par paquet : préparer les LANCER (variables lues une fois par chaîne et production, ou LANCER déjà préparé
        // pendant la fenêtre d'anticipation), CAS groupé, envoi des seuls runs pris, puis paquet suivant ; le premier
        // LANCER part sans attendre la préparation des autres
        int envoyes = 0;
        long prisALHeure = 0;
        long prisDuCache = 0;
        for (int debut = 0; debut < prets.size(); debut += TAILLE_LOT) {
            if (!registre.estConnecteIci(agentId)) {
                break; // session perdue : les runs restants attendent PENDING
            }
            List<Run> lot = prets.subList(debut, Math.min(prets.size(), debut + TAILLE_LOT));
            long t0 = System.nanoTime();
            // 1) LANCER construits (payload invalide : run en échec ; autre erreur : laissé PENDING)
            Map<Long, String> paquet = new LinkedHashMap<>();
            Map<Long, MessageAgent.Lancer> messages = new LinkedHashMap<>();
            Set<Long> duCache = new java.util.HashSet<>();
            List<Run> aConstruire = new ArrayList<>();
            Map<Long, String> empreintes = lot.stream().anyMatch(r -> cache.contient(r.getId()))
                    ? empreintesDuLot(lot) : Map.of();
            for (Run run : lot) {
                String lancementId = UUID.randomUUID().toString();
                MessageAgent.Lancer pris = empreintes.isEmpty() ? null
                        : cache.prendre(run, lancementId, empreintes.get(run.getId()), maintenant);
                if (pris != null) {
                    messages.put(run.getId(), pris);
                    paquet.put(run.getId(), lancementId);
                    duCache.add(run.getId());
                } else {
                    aConstruire.add(run);
                }
            }
            Map<Long, Map<String, String>> variablesDuLot = aConstruire.isEmpty() ? Map.of() : variablesDuLot(aConstruire);
            for (Run run : aConstruire) {
                String lancementId = UUID.randomUUID().toString();
                try {
                    Map<String, String> resolues = variablesDuLot != null ? variablesDuLot.get(run.getId())
                            : variables.resolve(run);
                    messages.put(run.getId(), lancer(run, lancementId, resolues));
                    paquet.put(run.getId(), lancementId);
                } catch (PayloadInvalide e) {
                    // le payload est validé à l'enregistrement du job : ne devrait pas arriver ; CAS sur PENDING
                    log.error("Run {} : {} ; run en échec sans remise", run.getId(), e.getMessage());
                    runState.echecAvantRemise(run.getId(), e.getMessage());
                } catch (RuntimeException e) {
                    // un run en erreur (variables illisibles…) ne bloque pas les suivants ; ni message ni valeur (secrets)
                    log.error("Run {} : préparation du LANCER impossible ({}) ; run laissé PENDING, suivant", run.getId(),
                            e.getClass().getSimpleName());
                }
            }
            // l'ordre de remise reste celui des identifiants de run
            Map<Long, String> ordonne = new LinkedHashMap<>();
            Map<Long, MessageAgent.Lancer> messagesOrdonnes = new LinkedHashMap<>();
            for (Run run : lot) {
                if (paquet.containsKey(run.getId())) {
                    ordonne.put(run.getId(), paquet.get(run.getId()));
                    messagesOrdonnes.put(run.getId(), messages.get(run.getId()));
                }
            }
            paquet = ordonne;
            messages = messagesOrdonnes;
            long t1 = System.nanoTime();
            // 2) CAS groupé (une transaction, un fsync)
            Set<Long> enAttente = new java.util.HashSet<>(aLHeure);
            enAttente.retainAll(paquet.keySet());
            Set<Long> pris;
            try {
                pris = runState.remettreAgentLot(agentId, paquet, enAttente);
            } catch (RuntimeException e) {
                log.warn("Remise par lot à l'agent {} en échec ({}) : repli sur la remise unitaire", agentId,
                        e.getClass().getSimpleName());
                pris = new java.util.LinkedHashSet<>();
                for (Map.Entry<Long, String> en : paquet.entrySet()) {
                    if (runState.remettreAgent(en.getKey(), agentId, en.getValue())) {
                        pris.add(en.getKey());
                    }
                }
            }
            long t2 = System.nanoTime();
            // 3) envoi des seuls runs pris
            Set<Long> productionsADemarrer = new java.util.LinkedHashSet<>();
            for (Run run : lot) {
                Long id = run.getId();
                if (!paquet.containsKey(id)) {
                    continue;
                }
                if (!pris.contains(id)) {
                    log.debug("Run {} : remise à l'agent {} perdue (CAS), rien n'est envoyé", id, agentId);
                    continue;
                }
                if (aLHeure.contains(id)) {
                    prisALHeure++;
                    productionsADemarrer.add(run.getProduction().getId());
                }
                String lancementId = paquet.get(id);
                if (registre.envoyer(agentId, messages.get(id))) {
                    envoyes++;
                    if (duCache.contains(id)) {
                        prisDuCache++;
                        cache.compterUtilise();
                    }
                    log.debug("Run {} remis à l'agent {} (lancement {})", id, agentId, lancementId);
                } else {
                    log.warn("Run {} : envoi du LANCER {} à l'agent {} impossible ; le run reste RUNNING, renvoi après {}"
                            + " s sans RECU", id, lancementId, agentId, proprietes.getRenvoiSecondes());
                }
            }
            long t3 = System.nanoTime();
            demarrerLesProductions(productionsADemarrer, maintenant);
            prepNs += t1 - t0;
            casNs += t2 - t1;
            envoiNs += t3 - t2;
        }
        dernieresDurees.set(new long[]{prepNs, casNs, envoiNs, prisALHeure, prisDuCache});
        return envoyes;
    }

    /**
     * Remise sur le magasin (mode redis) : runs prêts de la file de l'agent, LANCER préparés (variables lues par run), remise
     * atomique acquittée (WAIT) par {@link RunStateService#remettreAgentLotMagasin} puis envoi des seuls runs remis. Aucun
     * LANCER sans remise acquittée ; lot non acquitté ou en erreur : les runs sont revenus en file, rien n'est envoyé.
     */
    private int remettreRunsMagasin(Long agentId, Agent agent) {
        long places = agent.getRunsMax() - redis.enCours(agentId);
        if (places <= 0) {
            return 0;
        }
        List<com.homelab.app.execution.MagasinAgents.RunRef> prets = redis.pretsPourAgent(agentId, (int) places);
        int envoyes = 0;
        for (int debut = 0; debut < prets.size(); debut += TAILLE_LOT) {
            if (!registre.estConnecteIci(agentId)) {
                break; // session perdue : les runs restants attendent PENDING dans la file
            }
            Map<com.homelab.app.execution.MagasinAgents.RunRef, MessageAgent.Lancer> messages = new LinkedHashMap<>();
            List<com.homelab.app.execution.MagasinAgents.Remise> demandes = new ArrayList<>();
            for (com.homelab.app.execution.MagasinAgents.RunRef ref : prets.subList(debut, Math.min(prets.size(), debut + TAILLE_LOT))) {
                String lancementId = UUID.randomUUID().toString();
                try {
                    Run run = redis.construireRun(ref).orElse(null);
                    if (run == null) {
                        continue;
                    }
                    messages.put(ref, lancer(run, lancementId, variables.resolve(run)));
                    demandes.add(new com.homelab.app.execution.MagasinAgents.Remise(ref.productionId(), ref.runId(), lancementId));
                } catch (PayloadInvalide e) {
                    log.error("Run {} : {} ; run en échec sans remise", ref.runId(), e.getMessage());
                    redis.echecAvantRemise(ref.productionId(), ref.runId(), e.getMessage());
                } catch (RuntimeException e) {
                    log.error("Run {} : préparation du LANCER impossible ({}) ; run laissé PENDING, suivant", ref.runId(),
                            e.getClass().getSimpleName());
                }
            }
            List<com.homelab.app.execution.MagasinAgents.RunRef> pris;
            try {
                pris = runState.remettreAgentLotMagasin(agentId, demandes);
            } catch (RuntimeException e) {
                log.warn("Remise à l'agent {} en échec ({}) : rien n'est envoyé, la relecture reprendra", agentId,
                        e.getClass().getSimpleName());
                break;
            }
            for (com.homelab.app.execution.MagasinAgents.RunRef ref : pris) {
                MessageAgent.Lancer message = messages.get(ref);
                if (message != null && registre.envoyer(agentId, message)) {
                    envoyes++;
                } else {
                    log.warn("Run {} : envoi du LANCER à l'agent {} impossible ; le run reste RUNNING, renvoi après {} s sans RECU",
                            ref.runId(), agentId, proprietes.getRenvoiSecondes());
                }
            }
        }
        return envoyes;
    }

    /** Runs RUNNING de l'agent remis avant {@code avant} et sans accusé (le magasin en mode redis, sinon la base). */
    private List<Run> remisSansRecu(Long agentId, Instant avant) {
        if (redis == null) {
            return runs.remisSansRecu(agentId, avant);
        }
        List<Run> res = new ArrayList<>();
        for (com.homelab.app.execution.MagasinAgents.RunRef ref : redis.remisSansRecu(agentId, avant)) {
            redis.construireRun(ref).ifPresent(res::add);
        }
        return res;
    }

    /**
     * Productions {@code PENDING -> RUNNING} dont une étape de tête vient d'être remise « à l'heure » : ce que fait le moteur
     * à la fin de sa passe (CAS sur PENDING, idempotent : le moteur peut l'avoir fait avant ou le faire après). Après l'envoi
     * des LANCER ; un échec n'est pas grave, le moteur le fera au tick suivant.
     */
    private void demarrerLesProductions(Set<Long> productions, Instant maintenant) {
        if (productions.isEmpty()) {
            return;
        }
        try {
            runState.demarrerProductionsLot(new ArrayList<>(productions), maintenant);
        } catch (RuntimeException e) {
            log.warn("Démarrage des productions remises à l'heure impossible ({}) : le moteur le fera",
                    e.getClass().getSimpleName());
        }
    }

    /** Empreintes de variables des runs du paquet ; vide si la lecture échoue (le cache n'est alors pas utilisé). */
    private Map<Long, String> empreintesDuLot(List<Run> lot) {
        try {
            return variables.empreintes(lot);
        } catch (RuntimeException e) {
            log.warn("Empreintes des variables du paquet illisibles ({}) : LANCER reconstruits", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** Variables de tous les runs du paquet en une transaction ; {@code null} si elle échoue (repli run par run). */
    private Map<Long, Map<String, String>> variablesDuLot(List<Run> lot) {
        try {
            return variables.resolveLot(lot);
        } catch (RuntimeException e) {
            log.warn("Variables du paquet illisibles en lot ({}) : repli run par run", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Renvoie le même {@code LANCER} (même {@code lancementId}) pour chaque run {@code RUNNING} figé sur l'agent, sans
     * {@code RECU} et remis depuis plus de {@code renvoi-secondes}, que l'agent ne connaît pas. Un lancement que l'agent
     * cite dans {@code connusDeLAgent} (les {@code enCours} de son {@code BONJOUR}) vaut accusé de réception
     * ({@code recu_le} posé) et n'est jamais renvoyé. Le renvoi est réservé par un CAS sur {@code remis_le} : un seul
     * fil ou une seule réplique renvoie par fenêtre de 60 s.
     *
     * @return nombre de {@code LANCER} renvoyés
     */
    public int renvoyerNonRecus(Long agentId, Set<String> connusDeLAgent) {
        if (!registre.estConnecteIci(agentId)) {
            return 0;
        }
        for (String connu : connusDeLAgent) {
            runState.marquerRecu(agentId, connu);
        }
        Instant avant = horloge.now().minusSeconds(proprietes.getRenvoiSecondes());
        int renvoyes = 0;
        for (Run run : remisSansRecu(agentId, avant)) {
            String lancementId = run.getLancementId();
            if (lancementId == null || connusDeLAgent.contains(lancementId)) {
                continue;
            }
            if (!registre.estConnecteIci(agentId)) {
                break;
            }
            MessageAgent.Lancer lancer;
            try {
                lancer = lancer(run, lancementId);
            } catch (PayloadInvalide e) {
                log.error("Run {} : {} ; LANCER {} non renvoyé", run.getId(), e.getMessage(), lancementId);
                continue;
            } catch (RuntimeException e) {
                log.error("Run {} : préparation du renvoi du LANCER {} impossible ({}) ; suivant", run.getId(),
                        lancementId, e.getClass().getSimpleName());
                continue;
            }
            if (!runState.marquerRenvoi(run.getId(), lancementId, avant)) {
                continue; // reçu, terminé, ou déjà renvoyé par un autre fil / une autre réplique
            }
            if (registre.envoyer(agentId, lancer)) {
                renvoyes++;
                log.info("Run {} : LANCER {} renvoyé à l'agent {} (aucun RECU)", run.getId(), lancementId, agentId);
            } else {
                log.warn("Run {} : renvoi du LANCER {} à l'agent {} impossible", run.getId(), lancementId, agentId);
            }
        }
        return renvoyes;
    }

    /** {@code RECU} de l'agent : accusé posé par un UPDATE ciblé sur le {@code lancementId} figé sur cet agent. */
    public void recu(Long agentId, String lancementId) {
        if (!runState.marquerRecu(agentId, lancementId)) {
            log.debug("RECU de l'agent {} pour le lancement {} sans effet (inconnu, autre agent ou déjà reçu)",
                    agentId, lancementId);
        }
    }

    /**
     * Relecture « filet » de tous les agents connectés ici : renvois des lancements sans {@code RECU}, puis remise.
     * Sur une connexion vivante, les lancements connus de l'agent sont ceux qu'il a accusés ({@code recu_le} posé),
     * déjà exclus des renvois.
     *
     * @return nombre de {@code LANCER} envoyés (renvois compris)
     */
    public int relire() {
        int envoyes = 0;
        for (Long agentId : registre.agentsConnectesIci()) {
            try {
                viderOrdresSansBloquer(agentId, null);
                envoyes += renvoyerNonRecus(agentId, Set.of());
                envoyes += remettre(agentId, MetriquesRemise.RELECTURE);
            } catch (RuntimeException e) {
                log.warn("Relecture des runs de l'agent {} en échec ({})", agentId, e.getClass().getSimpleName());
            }
        }
        return envoyes;
    }

    /** {@link #viderOrdres} dont l'échec n'empêche ni le renvoi ni la remise qui suivent. */
    public void viderOrdresSansBloquer(Long agentId, Set<String> enCours) {
        try {
            viderOrdres(agentId, enCours);
        } catch (RuntimeException e) {
            log.warn("Ordres en file de l'agent {} non rejoués ({}) : la relecture reprendra", agentId,
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Rejoue les ordres mis en file pour l'agent (aujourd'hui {@code ARRETER}), dans l'ordre. Chaque ordre est d'abord
     * réservé par sa suppression (un seul fil, une seule réplique l'envoie), puis envoyé ; un envoi impossible remet
     * l'ordre en file. Appelé au {@code BONJOUR} (après l'application des résultats) avec les lancements que l'agent
     * déclare en cours : un ordre pour un lancement qu'il ne connaît plus (déjà terminé) est supprimé sans envoi. À la
     * relecture ({@code enCours} nul), tout est envoyé : un ordre mis en file par une autre réplique pendant que
     * l'agent est connecté ici est ainsi délivré.
     *
     * @return nombre d'ordres envoyés
     */
    public int viderOrdres(Long agentId, Set<String> enCours) {
        if (!registre.estConnecteIci(agentId)) {
            return 0;
        }
        int envoyes = 0;
        for (AgentOrdreEnAttente ordre : ordres.findByAgentIdOrderById(agentId)) {
            if (ordres.supprimer(ordre.getId()) != 1) {
                continue; // pris par un autre fil ou une autre réplique
            }
            if (enCours != null && !enCours.contains(ordre.getLancementId())) {
                log.info("Ordre {} de l'agent {} pour le lancement {} supprimé : lancement déjà terminé", ordre.getType(),
                        agentId, ordre.getLancementId());
                continue;
            }
            if ("ARRETER".equals(ordre.getType())
                    && registre.envoyer(agentId, new MessageAgent.Arreter(ordre.getLancementId()))) {
                envoyes++;
                log.info("ARRETER du lancement {} envoyé à l'agent {} (ordre en file)", ordre.getLancementId(), agentId);
            } else if ("ARRETER".equals(ordre.getType())) {
                ordres.save(new AgentOrdreEnAttente(agentId, ordre.getType(), ordre.getLancementId()));
                break; // session perdue : la reconnexion reprendra
            }
        }
        if (enCours != null) {
            envoyes += rejouerArretsPerdus(agentId, enCours);
        }
        return envoyes;
    }

    /**
     * Renvoie {@code ARRETER} pour chaque lancement que l'agent déclare en cours alors que son run est {@code ABORTED}
     * côté serveur et figé sur cet agent : l'{@code ARRETER} d'origine a pu être perdu (envoi accepté sur une
     * connexion à moitié morte, ordre en file déjà supprimé). Idempotent côté agent.
     */
    private int rejouerArretsPerdus(Long agentId, Set<String> enCours) {
        int envoyes = 0;
        for (String lancementId : enCours) {
            if (redis != null) {
                var ref = redis.runDuLancement(lancementId);
                boolean arrete = ref.isPresent() && redis.run(ref.get()).filter(r -> r.statut() == RunStatus.ABORTED).isPresent()
                        && redis.lancement(ref.get().productionId(), ref.get().runId())
                                .filter(l -> agentId.equals(l.agentId()) && l.lancementId().equals(lancementId)).isPresent();
                if (arrete && registre.envoyer(agentId, new MessageAgent.Arreter(lancementId))) {
                    envoyes++;
                }
                continue;
            }
            Optional<Run> run = runs.findByLancementId(lancementId);
            if (run.isPresent() && run.get().getStatus() == RunStatus.ABORTED
                    && agentId.equals(run.get().getAgentId())
                    && registre.envoyer(agentId, new MessageAgent.Arreter(lancementId))) {
                envoyes++;
                log.info("ARRETER du lancement {} renvoyé à l'agent {} (run {} ABORTED, lancement encore en cours)",
                        lancementId, agentId, run.get().getId());
            }
        }
        return envoyes;
    }

    // ------------------------------------------------------------------ LANCER

    /** Payload d'un job AGENT illisible (validé à l'enregistrement : ne devrait pas arriver). */
    static final class PayloadInvalide extends RuntimeException {
        PayloadInvalide(String message) {
            super(message);
        }
    }

    /**
     * Ordre de lancement du run : script et arguments du payload du job ({@code {"script": "/…", "args": ["…"]}}),
     * variables du run ({@link VariableService#resolve} puis les prédéfinies {@code APP0000_*}), délai du job.
     */
    private MessageAgent.Lancer lancer(Run run, String lancementId) {
        return lancer(run, lancementId, variables.resolve(run));
    }

    public MessageAgent.Lancer lancer(Run run, String lancementId, Map<String, String> resolues) {
        Job job = run.getJob();
        JsonNode racine;
        try {
            racine = job.getTaskPayload() == null ? null : json.readTree(job.getTaskPayload());
        } catch (JsonProcessingException e) {
            throw new PayloadInvalide("payload du job AGENT « " + job.getName() + " » illisible (JSON invalide)");
        }
        JsonNode script = racine == null ? null : racine.get("script");
        if (script == null || !script.isTextual() || script.asText().isBlank()) {
            throw new PayloadInvalide("payload du job AGENT « " + job.getName() + " » sans « script »");
        }
        List<String> args = new ArrayList<>();
        JsonNode liste = racine.get("args");
        if (liste != null && liste.isArray()) {
            liste.forEach(a -> args.add(a.asText()));
        }
        Map<String, String> vars = new LinkedHashMap<>(resolues);
        vars.put(VAR_RUN_ID, String.valueOf(run.getId()));
        vars.put(VAR_JOB, job.getName());
        vars.put(VAR_CHAINE, run.getProduction().getChain().getName());
        vars.put(VAR_DATE_PRODUCTION, run.getProduction().getDateProduction().toString());
        int timeout = job.getTimeoutSeconds() != null ? job.getTimeoutSeconds() : timeoutDefautSecondes;
        return new MessageAgent.Lancer(lancementId, run.getId(), script.asText(), args, vars, timeout);
    }

    // ------------------------------------------------------------------ cycle de vie

    @PostConstruct
    void demarrer() {
        int n = Math.max(1, proprietes.getRemiseThreads());
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        pool = Executors.newFixedThreadPool(n, r -> {
            Thread t = new Thread(r, "agents-remise-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        fil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agents-relecture");
            t.setDaemon(true);
            return t;
        });
        long periode = Math.max(100, proprietes.getRelectureMs());
        fil.scheduleWithFixedDelay(() -> {
            try {
                relire();
            } catch (RuntimeException e) {
                log.warn("Relecture des runs à remettre en échec ({})", e.getClass().getSimpleName());
            }
        }, periode, periode, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (fil != null) {
            fil.shutdownNow();
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }
}
