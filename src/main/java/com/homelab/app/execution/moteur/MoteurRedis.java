package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatReservation;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.ResultatTransition;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.PorteLogique;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Moteur du mode redis : évalue les productions dues, met en file les runs prêts, prend ceux que les places permettent et
 * les démarre (acquittement WAIT) avant de les lancer. Tourne sur CHAQUE réplique, sans lease : la non double exécution
 * tient à la prise (retrait de la file dans un script) et au jeton de démarrage.
 *
 * <p>Avancement par événement : la fin d'un run (script {@code terminer}) réinscrit sa production parmi les productions à
 * évaluer. L'évaluation retire la production AVANT de la lire (une fin survenue ensuite la réinscrit : rien n'est perdu), fait
 * avancer ses runs jusqu'à stabilité (prêts, sauts de propagation, portes, erreur d'application) puis la clôture si tous ses
 * runs sont terminaux. Une production qui n'attend que des runs en cours n'est plus inscrite : plus de famine d'évaluation.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class MoteurRedis {

    private static final Logger log = LoggerFactory.getLogger(MoteurRedis.class);

    /** Origine des scores de file (ms) : garde les scores exacts en double (< 2^53). */
    static final long ORIGINE_SCORE_MS = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    static final int PRIORITE_BORNE = 1000;
    /** Productions évaluées au plus par cycle. */
    private static final int PRODUCTIONS_PAR_CYCLE = 1000;
    /** Prises successives par type dans un cycle tant que la file est pleine (vague de runs prêts). */
    private static final int TOURS_PAR_CYCLE = 8;
    /** Échéances de retry et prises périmées traitées au plus par cycle. */
    private static final int ECHEANCES_PAR_CYCLE = 500;
    /** Délai (ms) avant de réévaluer une production dont l'évaluation a échoué (configuration illisible, base indisponible). */
    static final long REEVALUATION_APRES_ECHEC_MS = 5_000;

    /** Retries à réserver, ressources libérées et attentes examinées au plus par cycle. */
    private static final int RESSOURCES_PAR_CYCLE = 500;

    private final MagasinExecutions magasin;
    private final SourceConfiguration source;
    private final Map<JobType, RunExecutor> executeurs = new EnumMap<>(JobType.class);
    private final MetriquesSla sla;
    private final SchedulerMetrics metrics;
    private final SchedulerProperties proprietes;
    private final ClockService clock;
    private final String instance;
    /** Battement, orphelins, échéances et remises échouées ; {@code null} sans entretien (tests du moteur seul). */
    private final EntretienMoteur entretien;
    /** Dernier balayage des ressources (ms) : au plus un toutes les {@code scheduler.moteur.secours-ressources-ms}. */
    private final java.util.concurrent.atomic.AtomicLongArray derniersBalayages;
    private final BarriereLiens barriere;

    /** Journal d'exploitation (#266) ; absent des montages de test qui n'en ont pas besoin. */
    private com.homelab.app.scheduler.JournalSysteme journal;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJournal(com.homelab.app.scheduler.JournalSysteme journal) {
        this.journal = journal;
    }
    private ConclusionSousChaines conclusion;
    /** Remise aux agents (absente si {@code scheduler.agents.enabled=false} ou dans les tests qui construisent le moteur à la main). */
    @Autowired(required = false)
    private com.homelab.app.agent.RemiseDesRuns remise;

    @Autowired
    public MoteurRedis(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                       MetriquesSla sla, SchedulerMetrics metrics, SchedulerProperties proprietes,
                       ClockService clock, LeaseService lease, EntretienMoteur entretien) {
        this(magasin, source, executeurs, sla, metrics, proprietes, clock, lease.instanceId(), entretien);
    }

    public MoteurRedis(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                       MetriquesSla sla, SchedulerMetrics metrics, SchedulerProperties proprietes,
                       ClockService clock, String instance) {
        this(magasin, source, executeurs, sla, metrics, proprietes, clock, instance, null);
    }

    public MoteurRedis(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                       MetriquesSla sla, SchedulerMetrics metrics, SchedulerProperties proprietes,
                       ClockService clock, String instance, EntretienMoteur entretien) {
        this.entretien = entretien;
        this.magasin = magasin;
        this.source = source;
        executeurs.forEach(e -> this.executeurs.put(e.type(), e));
        this.sla = sla;
        this.metrics = metrics;
        this.proprietes = proprietes;
        this.clock = clock;
        this.instance = instance;
        this.barriere = new BarriereLiens(magasin, source, clock);
        int shards = Math.max(1, magasin.nombreDeShards());
        this.dernieresDues = new java.util.concurrent.atomic.AtomicIntegerArray(shards);
        this.versionsLues = new java.util.concurrent.atomic.AtomicLongArray(shards);
        this.derniersSecours = new java.util.concurrent.atomic.AtomicLongArray(shards);
        this.derniersBalayages = new java.util.concurrent.atomic.AtomicLongArray(shards);
        this.versionsRessourcesLues = new Map[shards];
        for (int i = 0; i < shards; i++) {
            versionsLues.set(i, -1);
            versionsRessourcesLues[i] = new java.util.concurrent.ConcurrentHashMap<>();
        }
        this.poolsEvaluation = new java.util.concurrent.atomic.AtomicReferenceArray<>(shards);
    }

    /** Retard de démarrage observé pour la contre-pression (#259) ; absent dans les tests qui construisent le moteur à la main. */
    private volatile ObservateurRetardDemarrage observateurRetard;

    @Autowired(required = false)
    public void setObservateurRetard(ObservateurRetardDemarrage observateurRetard) {
        this.observateurRetard = observateurRetard;
    }

    /** Conclusion des sous-chaînes (mode redis) ; absente dans les tests qui n'en ont pas besoin. */
    @Autowired(required = false)
    public void setConclusion(ConclusionSousChaines conclusion) {
        this.conclusion = conclusion;
    }

    /**
     * Un cycle : retries échus et prises périmées remis en file, évaluation des productions dues, puis, par type d'exécuteur,
     * prise, démarrage par lot et lancement.
     */
    public void cycle() {
        for (int i = 0; i < nombreDeShards(); i++) {
            cycle(i);
        }
    }

    /** Cycle complet sur les files globales d'UN shard (les lancements et clés par production passent par le magasin routé). */
    public void cycle(int shard) {
        long debut = System.nanoTime();
        entretenir(shard);
        evaluerEtConclure(shard);
        prendreEtLancer(shard, debut, false);
    }

    /** Nombre de shards (1 sans sharding). */
    public int nombreDeShards() {
        return Math.max(1, magasin.nombreDeShards());
    }

    /** Magasin des files globales du shard (le magasin lui-même sans sharding). */
    private MagasinExecutions deShard(int shard) {
        return magasin.nombreDeShards() <= 1 ? magasin : magasin.pourShard(shard);
    }

    /** Cycle sans évaluation : celle-ci tourne dans sa propre boucle ({@link #cycleEvaluation()}). */
    public void cycleSansEvaluation() {
        for (int i = 0; i < nombreDeShards(); i++) {
            cycleSansEvaluation(i);
        }
    }

    public void cycleSansEvaluation(int shard) {
        entretenir(shard);
        prendreEtLancer(shard, System.nanoTime(), false);
    }

    /**
     * Prise et lancement seuls, pour une boucle de prise supplémentaire ({@code scheduler.moteur.prise-boucles} > 1) : une rafale
     * de runs prêts se vide par plusieurs boucles à la fois. Les types qui se lancent en série ou sous une limite globale
     * (SUB_CHAIN, K8S_JOB) restent à la boucle principale ; la prise est atomique côté Redis, deux boucles ne prennent jamais le
     * même run.
     */
    public void cyclePriseSupplementaire() {
        for (int i = 0; i < nombreDeShards(); i++) {
            cyclePriseSupplementaire(i);
        }
    }

    public void cyclePriseSupplementaire(int shard) {
        prendreEtLancer(shard, System.nanoTime(), true);
    }

    /** Une passe d'évaluation des productions dues, enchaînée sans pause par {@link BoucleMoteur} tant qu'il en reste. */
    public void cycleEvaluation() {
        for (int i = 0; i < nombreDeShards(); i++) {
            cycleEvaluation(i);
        }
    }

    public void cycleEvaluation(int shard) {
        evaluerEtConclure(shard);
    }

    /** Productions dues vues par la dernière évaluation (tous shards ; 0 = la boucle d'évaluation peut dormir). */
    public int dernieresDues() {
        int somme = 0;
        for (int i = 0; i < nombreDeShards(); i++) {
            somme += dernieresDues.get(i);
        }
        return somme;
    }

    /** Productions dues vues par la dernière évaluation d'un shard. */
    public int dernieresDues(int shard) {
        return dernieresDues.get(shard);
    }

    private final java.util.concurrent.atomic.AtomicIntegerArray dernieresDues;

    /** Dernière version de libération des jetons lue par chaque shard (plusieurs shards) : -1 = jamais lue. */
    private final java.util.concurrent.atomic.AtomicLongArray versionsLues;
    /** Dernier réveil de secours (ms) par shard. */
    private final java.util.concurrent.atomic.AtomicLongArray derniersSecours;
    /** Dernière version de libération vue par ressource, par shard : une ressource n'est ré-essayée que si la sienne a changé. */
    @SuppressWarnings("unchecked")
    private final Map<Long, Long>[] versionsRessourcesLues;

    private void entretenir(int shard) {
        if (entretien != null) {
            entretien.entretenir(shard);
        }
        Instant maintenant = clock.now();
        MagasinExecutions m = deShard(shard);
        m.relancerRetries(maintenant, ECHEANCES_PAR_CYCLE);
        int reprises = m.reprendrePrisesPerimees(maintenant, proprietes.getMoteur().getPrisePerimeeMs(), ECHEANCES_PAR_CYCLE);
        if (reprises > 0) {
            log.warn("{} run(s) pris mais jamais démarrés remis en file (réplique morte ou lancement abandonné)", reprises);
        }
        reserverEtEveiller(shard, maintenant);
    }

    private void evaluerEtConclure(int shard) {
        if (magasin instanceof com.homelab.app.execution.shard.MagasinShards shards) {
            try {
                relais(shards).cycle(shard); // barrière des liens entre shards : notifications sortantes de ce shard
            } catch (RuntimeException e) {
                // le relais ne bloque jamais l'évaluation ; les notifications restent en base (journal limité à une fois par minute)
                long maintenantMs = System.currentTimeMillis();
                long dernier = dernierAvertissementRelais.get();
                if (maintenantMs - dernier >= 60_000 && dernierAvertissementRelais.compareAndSet(dernier, maintenantMs)) {
                    log.warn("Relais de la barrière des liens (shard {}) en échec, notifications reprises au cycle suivant : {}",
                            shard, e.toString());
                }
            }
        }
        long avantEvaluation = System.nanoTime();
        evaluer(shard);
        metrics.moteurCycle("evaluation", System.nanoTime() - avantEvaluation);
        if (conclusion != null) {
            conclusion.rejouer(shard); // les filles de CE shard : la conclusion ne dépend plus du shard 0
        }
    }

    private void prendreEtLancer(int shard, long debut, boolean supplementaire) {
        MagasinExecutions files = deShard(shard);
        int parts = nombreDeShards();
        long apresEvaluation = System.nanoTime();
        int lot = proprietes.getMoteur().getPriseLot();
        for (Map.Entry<JobType, RunExecutor> e : executeurs.entrySet()) {
            JobType type = e.getKey();
            if (type == JobType.AGENT) {
                continue; // remis par RemiseDesRuns (file de l'agent), pas pris par le moteur
            }
            if (supplementaire && (type == JobType.SUB_CHAIN || type == JobType.K8S_JOB)) {
                continue; // lancés en série / sous limite globale : boucle principale seulement
            }
            int limiteGlobale = type == JobType.K8S_JOB ? proprietes.getK8s().getMaxConcurrent() : 0;
            // plafond global réparti à parts égales entre shards (comme la façade)
            int limite = limiteGlobale > 0 ? (limiteGlobale + parts - 1) / parts : limiteGlobale;
            // une vague de runs prêts (déclencheurs alignés) se vide par tours successifs, sans repasser par l'évaluation ni la pause
            for (int tour = 0; tour < TOURS_PAR_CYCLE; tour++) {
                int places = e.getValue().placesLibres();
                if (places <= 0) {
                    break;
                }
                List<Prise> prises = files.prendre(type, lot, places, limite, instance, clock.now());
                if (prises.isEmpty()) {
                    break;
                }
                metrics.moteurPrises(type.name(), prises.size());
                try {
                    lancerLot(e.getValue(), prises);
                } catch (RuntimeException ex) {
                    // les prises sans démarrage reviendront en file par la reprise des prises périmées
                    log.error("Lot de {} run(s) {} : démarrage en échec ({})", prises.size(), type, ex.toString());
                    break;
                }
                if (prises.size() < Math.min(lot, places)) {
                    break; // file vidée
                }
            }
        }
        long fin = System.nanoTime();
        metrics.moteurCycle("prise", fin - apresEvaluation);
        metrics.moteurCycle("total", fin - debut);
    }

    /**
     * Ressources : balayage périodique, réservation des retries échus, puis réveil des attentes des ressources dont des jetons
     * ont été rendus. Une attente qui ne passe pas reste en place.
     */
    private void reserverEtEveiller(int shard, Instant maintenant) {
        MagasinExecutions m = deShard(shard);
        long dernier = derniersBalayages.get(shard);
        if (maintenant.toEpochMilli() - dernier >= proprietes.getMoteur().getSecoursRessourcesMs() && derniersBalayages.compareAndSet(shard, dernier, maintenant.toEpochMilli())) {
            try {
                int rendus = m.balayerRessources(maintenant);
                if (rendus > 0) {
                    log.warn("{} run(s) ont rendu des jetons de ressources par le balayage (fin sans libération ou réservation périmée)", rendus);
                }
            } catch (RuntimeException e) {
                log.error("Balayage des ressources en échec ({})", e.toString());
            }
        }
        for (RefRun ref : m.aReserver(RESSOURCES_PAR_CYCLE)) {
            try {
                Optional<EtatRun> run = magasin.run(ref.productionId(), ref.runId());
                if (run.isPresent() && run.get().statut() == RunStatus.PENDING) {
                    reserverPuisMettreEnFile(ref.productionId(), run.get(), null, maintenant, -1);
                }
            } catch (RuntimeException e) {
                m.reinscrireAReserver(ref); // jamais perdu : repris au cycle suivant
                log.error("Run {} : réservation des ressources en échec ({})", ref.runId(), e.toString());
            }
        }
        if (nombreDeShards() > 1) {
            eveillerParVersion(shard, m, maintenant);
            return;
        }
        for (long ressource : m.ressourcesLiberees(RESSOURCES_PAR_CYCLE)) {
            try {
                eveiller(m, ressource, maintenant);
            } catch (RuntimeException e) {
                m.signalerRessource(ressource); // réveil jamais perdu
                log.error("Ressource {} : réveil des attentes en échec ({})", ressource, e.toString());
            }
        }
    }

    /**
     * Plusieurs shards : les jetons sont sur le coordinateur, l'attente sur le shard de chaque run. Chaque shard compare la
     * version de libération (une commande par cycle) à la dernière qu'il a lue et ré-essaie alors ses propres attentes. La
     * version est lue AVANT le traitement et n'est retenue qu'après : une libération pendant le traitement est vue au cycle suivant.
     */
    private void eveillerParVersion(int shard, MagasinExecutions m, Instant maintenant) {
        long version;
        try {
            version = magasin.versionLiberations();
        } catch (RuntimeException e) { // coordinateur injoignable : ni prise ni lancement des autres ressources ne s'arrêtent
            log.error("Shard {} : version de libération illisible ({}), réveil repris au cycle suivant", shard, e.toString());
            return;
        }
        // Secours : une libération peut tomber entre un refus de réservation et l'inscription en attente, après que ce shard a
        // retenu la version ; le run attendrait alors la libération suivante. Les attentes sont donc AUSSI ré-essayées au moins
        // toutes les secours-ressources-ms, version inchangée (choisi plutôt qu'une relecture de version après chaque
        // inscription : une commande par shard et par période au lieu d'une par attente, et il couvre aussi une erreur de réveil).
        long dernierSecours = derniersSecours.get(shard);
        boolean secours = maintenant.toEpochMilli() - dernierSecours >= proprietes.getMoteur().getSecoursRessourcesMs();
        if (version == versionsLues.get(shard) && !secours) {
            return;
        }
        try {
            List<Long> ressources = m.ressourcesEnAttente();
            List<Long> versions = magasin.versionsLiberations(ressources); // lues AVANT le traitement
            Map<Long, Long> lues = versionsRessourcesLues[shard];
            for (int i = 0; i < ressources.size(); i++) {
                long ressource = ressources.get(i);
                if (secours || !versions.get(i).equals(lues.get(ressource))) { // seules les ressources dont des jetons ont été rendus
                    eveiller(m, ressource, maintenant);
                    lues.put(ressource, versions.get(i));
                }
            }
            lues.keySet().retainAll(ressources);
            versionsLues.set(shard, version);
            if (secours) {
                derniersSecours.set(shard, maintenant.toEpochMilli());
            }
        } catch (RuntimeException e) {
            log.error("Shard {} : réveil des attentes de ressources en échec ({}), repris au cycle suivant", shard, e.toString());
        }
    }

    private void eveiller(MagasinExecutions m, long ressource, Instant maintenant) {
        for (RefRun ref : m.enAttente(ressource, RESSOURCES_PAR_CYCLE)) {
            Optional<EtatRun> run = magasin.run(ref.productionId(), ref.runId());
            if (run.isEmpty() || run.get().statut() != RunStatus.PENDING) {
                m.retirerAttente(ressource, ref); // arrêté ou terminé depuis : plus rien à réveiller
                continue;
            }
            reserverPuisMettreEnFile(ref.productionId(), run.get(), null, maintenant, ressource);
        }
    }

    /**
     * Évalue les productions dues. Chacune est retirée des productions à évaluer AVANT d'être lue ; en cas d'erreur elle est
     * réinscrite quelques secondes plus tard.
     *
     * @return nombre de runs passés PENDING
     */
    public int evaluer() {
        int total = 0;
        for (int i = 0; i < nombreDeShards(); i++) {
            total += evaluer(i);
        }
        return total;
    }

    private volatile com.homelab.app.execution.shard.RelaisBarriere relais;
    private final java.util.concurrent.atomic.AtomicLong dernierAvertissementRelais = new java.util.concurrent.atomic.AtomicLong();

    private com.homelab.app.execution.shard.RelaisBarriere relais(com.homelab.app.execution.shard.MagasinShards shards) {
        com.homelab.app.execution.shard.RelaisBarriere r = relais;
        if (r == null) {
            r = new com.homelab.app.execution.shard.RelaisBarriere(shards, clock::now, proprietes.getMoteur().getRelaisBarriereLot());
            relais = r;
        }
        return r;
    }

    /** Évalue les productions dues d'un shard ({@code evaluee}, {@code reinscrire} et la lecture passent par le magasin routé). */
    public int evaluer(int shard) {
        Instant maintenant = clock.now();
        List<Long> dues = deShard(shard).aEvaluer(maintenant, PRODUCTIONS_PAR_CYCLE);
        dernieresDues.set(shard, dues.size());
        int fils = Math.min(proprietes.getMoteur().getEvaluationThreads(), dues.size());
        if (fils <= 1) {
            int prepares = 0;
            for (long id : dues) {
                prepares += evaluerSure(id, maintenant);
            }
            return prepares;
        }
        // productions indépendantes : évaluées en parallèle (chacune a été retirée des productions à évaluer avant sa lecture)
        java.util.concurrent.atomic.AtomicInteger prepares = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger suivante = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> travaux = new ArrayList<>(fils);
        for (int i = 0; i < fils; i++) {
            travaux.add(poolEvaluation(shard).submit(() -> {
                int k;
                while ((k = suivante.getAndIncrement()) < dues.size()) {
                    prepares.addAndGet(evaluerSure(dues.get(k), maintenant));
                }
            }));
        }
        for (java.util.concurrent.Future<?> t : travaux) {
            try {
                t.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException e) {
                log.error("Évaluation parallèle en échec ({})", e.getCause().toString());
            }
        }
        return prepares.get();
    }

    /** Un pool d'évaluation par shard : {@code evaluation-threads} s'applique par shard. */
    private final java.util.concurrent.atomic.AtomicReferenceArray<java.util.concurrent.ExecutorService> poolsEvaluation;

    private java.util.concurrent.ExecutorService poolEvaluation(int shard) {
        java.util.concurrent.ExecutorService p = poolsEvaluation.get(shard);
        if (p == null) {
            synchronized (this) {
                p = poolsEvaluation.get(shard);
                if (p == null) {
                    java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                    String prefixe = nombreDeShards() > 1 ? "moteur-evaluation-" + shard + "-" : "moteur-evaluation-";
                    p = java.util.concurrent.Executors.newFixedThreadPool(proprietes.getMoteur().getEvaluationThreads(), r -> {
                        Thread t = new Thread(r, prefixe + n.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    });
                    poolsEvaluation.set(shard, p);
                }
            }
        }
        return p;
    }

    /** Évalue une production ; en cas d'erreur elle est réinscrite quelques secondes plus tard. */
    private int evaluerSure(long id, Instant maintenant) {
        try {
            magasin.evaluee(id);
            return evaluerProduction(id, maintenant);
        } catch (RuntimeException e) {
            log.error("Production {} : évaluation en échec ({}), reprise dans {} s", id, e.toString(),
                    REEVALUATION_APRES_ECHEC_MS / 1000);
            try {
                magasin.reinscrire(id, maintenant.plusMillis(REEVALUATION_APRES_ECHEC_MS));
            } catch (RuntimeException ignore) {
                // magasin injoignable : les fins ou l'échéance suivante la réinscriront
            }
            return 0;
        }
    }

    /**
     * Fait avancer une production : runs prêts mis en file, sauts de propagation, portes, erreur d'application, jusqu'à
     * stabilité (l'état est tenu à jour localement : un saut peut en déclencher un autre dans la même évaluation), puis clôture.
     */
    private int evaluerProduction(long id, Instant maintenant) {
        Optional<EtatProduction> lue = magasin.production(id);
        if (lue.isEmpty() || (lue.get().statut() != ProductionStatus.PENDING && lue.get().statut() != ProductionStatus.RUNNING)) {
            return 0;
        }
        EtatProduction production = lue.get();
        switch (barriere.evaluer(production)) {
            case ATTENTE -> {
                return 0; // réveillée par la clôture d'une source (index des dépendantes) ou à la fin de la date
            }
            case NON_SATISFAITE -> {
                sauter(production, maintenant);
                return 0;
            }
            case SATISFAITE -> { }
        }
        List<EtatRun> runs = magasin.runsPourEvaluation(id);
        // configuration des jobs en attente chargée en bloc : sinon deux requêtes par run lorsqu'il devient prêt
        source.preparerConfigs(runs.stream().filter(r -> r.statut() == RunStatus.WAITING).map(EtatRun::jobId).toList());
        Map<Long, EtatRun> parEtape = new HashMap<>();
        runs.forEach(r -> parEtape.put(r.etapeId(), r));
        int prepares = 0;
        boolean change = true;
        while (change) {
            change = false;
            for (EtatRun run : new ArrayList<>(parEtape.values())) {
                if (run.statut() != RunStatus.WAITING) {
                    continue;
                }
                List<Boolean> entrees = satisfactions(production, run, parEtape);
                if (entrees == null) {
                    continue; // un prérequis n'est pas terminé
                }
                EtatRun apres = switch (run.type()) {
                    case GATE -> traiterPorte(production, run, entrees, maintenant);
                    case ERREUR_APPLICATION -> traiterErreurApplication(production, run, entrees, maintenant);
                    default -> traiterOrdinaire(production, run, entrees, maintenant);
                };
                if (apres != null) {
                    parEtape.put(run.etapeId(), apres);
                    change = true;
                    if (apres.statut() == RunStatus.PENDING) {
                        prepares++;
                    }
                }
            }
        }
        cloturer(production, parEtape.values(), maintenant);
        return prepares;
    }

    /** Un lien entre applications n'est pas satisfait : runs WAITING -> SKIPPED puis production SKIPPED (pas un échec). */
    private void sauter(EtatProduction production, Instant maintenant) {
        for (EtatRun r : magasin.runs(production.id())) {
            if (r.statut() == RunStatus.WAITING) {
                transition(production, r, RunStatus.SKIPPED, null, maintenant);
            }
        }
        if (magasin.cloturer(production.id(), ProductionStatus.SKIPPED, maintenant)) {
            log.info("Production {} sautée : un lien vers une autre application n'est pas satisfait", production.id());
            if (journal != null) {
                journal.sautParBarriere(production.chaineId(), production.id());
            }
            if (conclusion != null) {
                conclusion.conclure(production.id());
            }
        }
    }

    /**
     * Satisfaction de chaque lien entrant selon sa condition ; {@code null} si un prérequis n'est pas terminé (le run attend).
     * Un saut décidé par l'opérateur compte comme terminé OK ; le SKIPPED de propagation reste un échec.
     */
    private List<Boolean> satisfactions(EtatProduction production, EtatRun run, Map<Long, EtatRun> parEtape) {
        List<Boolean> entrees = new ArrayList<>();
        for (SourceConfiguration.Prerequis p : source.prerequis(production.chaineId(), production.versionChaine(), run.etapeId())) {
            EtatRun prerequis = parEtape.get(p.etapeId());
            if (prerequis == null) {
                return null;
            }
            RunStatus st = prerequis.statut();
            if (st == RunStatus.WAITING || st == RunStatus.PENDING || st == RunStatus.RUNNING || st == RunStatus.HELD) {
                return null;
            }
            boolean sautOperateur = st == RunStatus.SKIPPED && prerequis.sauteParOperateur();
            boolean ok = st == RunStatus.DONE_OK || sautOperateur;
            boolean echec = st == RunStatus.DONE_KO || st == RunStatus.ABORTED || (st == RunStatus.SKIPPED && !sautOperateur);
            DependencyCondition condition = p.condition() != null ? p.condition() : DependencyCondition.ON_SUCCESS;
            entrees.add(switch (condition) {
                case ON_SUCCESS -> ok;
                case ON_FAILURE -> echec;
                case ALWAYS -> true;
            });
        }
        return entrees;
    }

    /** Run ordinaire dont les prérequis sont terminés : prêt (PENDING, en file) ou sauté par propagation. */
    private EtatRun traiterOrdinaire(EtatProduction production, EtatRun run, List<Boolean> entrees, Instant maintenant) {
        if (entrees.stream().allMatch(Boolean::booleanValue)) {
            return preparer(production, run, maintenant) ? avec(run, RunStatus.PENDING) : null;
        }
        return transition(production, run, RunStatus.SKIPPED, null, maintenant);
    }

    /**
     * Porte logique : évaluée sans exécuteur. Vraie = DONE_OK, fausse = SKIPPED (la production n'est pas en échec) ; un payload
     * illisible ou un nombre d'entrées invalide = DONE_KO.
     */
    private EtatRun traiterPorte(EtatProduction production, EtatRun run, List<Boolean> entrees, Instant maintenant) {
        PorteLogique.Operateur op;
        try {
            op = PorteLogique.lire(source.payload(run.jobId()));
        } catch (IllegalArgumentException e) {
            return transition(production, run, RunStatus.DONE_KO, e.getMessage(), maintenant);
        }
        String probleme = PorteLogique.problemeArite(op, entrees.size());
        if (probleme != null) {
            return transition(production, run, RunStatus.DONE_KO, probleme, maintenant);
        }
        boolean vraie = PorteLogique.evaluer(op, entrees);
        return transition(production, run, vraie ? RunStatus.DONE_OK : RunStatus.SKIPPED,
                "Porte " + op + " : " + (vraie ? "vraie" : "fausse") + " (entrées : " + entrees + ")", maintenant);
    }

    /**
     * Job ERREUR_APPLICATION : prérequis non satisfaits = SKIPPED ; satisfaits = production marquée en erreur (le premier message
     * est conservé) puis run DONE_OK. Payload illisible ou variable inconnue = DONE_KO.
     */
    private EtatRun traiterErreurApplication(EtatProduction production, EtatRun run, List<Boolean> entrees, Instant maintenant) {
        if (!entrees.stream().allMatch(Boolean::booleanValue)) {
            return transition(production, run, RunStatus.SKIPPED, null, maintenant);
        }
        String message;
        try {
            message = source.messageErreur(production, run);
        } catch (IllegalArgumentException | UnknownVariableException e) {
            return transition(production, run, RunStatus.DONE_KO, e.getMessage(), maintenant);
        }
        // production marquée d'abord (idempotent) : un arrêt entre les deux laisse le run WAITING, rejoué à la réévaluation
        magasin.marquerEnErreur(production.id(), message);
        return transition(production, run, RunStatus.DONE_OK, "Application mise en erreur : " + message, maintenant);
    }

    /** WAITING -> statut terminal (fin = maintenant, détails bornés) ; renvoie le run à jour, ou {@code null} si le CAS est perdu. */
    private EtatRun transition(EtatProduction production, EtatRun run, RunStatus cible, String details, Instant maintenant) {
        Map<String, String> champs = new HashMap<>();
        champs.put("fin", maintenant.toString());
        if (details != null) {
            champs.put("details", details.length() <= EtatRun.DETAILS_MAX ? details : details.substring(0, EtatRun.DETAILS_MAX));
        }
        if (magasin.transition(production.id(), run.id(), RunStatus.WAITING, cible, champs) != ResultatTransition.FAITE) {
            return null;
        }
        return avec(run, cible);
    }

    private static EtatRun avec(EtatRun r, RunStatus statut) {
        return new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), statut, r.tentative(), r.debut(), r.fin(),
                r.instance(), r.code(), r.motif(), false, r.details());
    }

    /**
     * Clôture si tous les runs sont terminaux. En erreur : un run {@code ABORTED}, un {@code DONE_KO} dont le job propage son
     * échec, ou une mise en erreur explicite (job ERREUR_APPLICATION). Le script relit les runs : un run remis en attente entre-temps
     * (opérateur) empêche la clôture.
     */
    private void cloturer(EtatProduction production, java.util.Collection<EtatRun> runs, Instant maintenant) {
        if (runs.isEmpty()) {
            return;
        }
        boolean ko = false;
        for (EtatRun r : runs) {
            switch (r.statut()) {
                case DONE_OK, SKIPPED -> { }
                case DONE_KO -> ko |= source.fin(r.jobId()).propagerErreur();
                case ABORTED -> ko = true;
                default -> {
                    return; // un run n'est pas terminé
                }
            }
        }
        ko |= magasin.enErreur(production.id());
        ProductionStatus cible = ko ? ProductionStatus.DONE_KO : ProductionStatus.DONE_OK;
        if (magasin.cloturer(production.id(), cible, maintenant)) {
            log.info("Production {} terminée : {}", production.id(), cible);
            if (ko) {
                metrics.productionKo();
            }
            if (conclusion != null) {
                conclusion.conclure(production.id()); // fille de sous-chaîne : conclut le run parent
            }
        }
    }

    /**
     * Geste « lancer sans attendre » (#265) : un run WAITING est mis en file comme s'il était prêt, sans évaluer ses prérequis
     * (ressources, agent et places d'exécution restent exigés). La production démarre avec lui : la barrière des liens ne la
     * retient plus. Faux si le run n'est plus WAITING.
     */
    public boolean lancerSansPrerequis(long productionId, long runId, Instant maintenant) {
        EtatProduction production = magasin.production(productionId).orElse(null);
        EtatRun run = magasin.run(productionId, runId).orElse(null);
        if (production == null || run == null || run.statut() != RunStatus.WAITING) {
            return false;
        }
        source.preparerConfigs(List.of(run.jobId()));
        return preparer(production, run, maintenant);
    }

    private boolean preparer(EtatProduction production, EtatRun run, Instant maintenant) {
        if (run.type() == JobType.AGENT) {
            return preparerAgent(production, run, maintenant);
        }
        int priorite = Math.max(-PRIORITE_BORNE, Math.min(PRIORITE_BORNE, source.priorite(run.jobId())));
        long score = (PRIORITE_BORNE - priorite) * 1_000_000_000_000L + (maintenant.toEpochMilli() - ORIGINE_SCORE_MS);
        if (source.aDesRessources(run.jobId())) {
            return reserverPuisMettreEnFile(production.id(), run, score, maintenant, -1);
        }
        return magasin.preparer(production.id(), run.id(), score, maintenant);
    }

    /**
     * Réserve tous les jetons du run (tout ou rien) puis le met en file de prêts à son rang ({@code score} nul = rang mémorisé).
     * Refus : le run reste PENDING, inscrit dans l'attente de la ressource qui manque, avec son motif. Si la transition vers la
     * file est perdue (run arrêté entre les deux scripts), les jetons sont rendus. Un second essai suit l'inscription en
     * attente : une ressource rendue entre le refus et l'inscription ne serait signalée à personne.
     *
     * @return vrai si le run est (ou reste) PENDING
     */
    private boolean reserverPuisMettreEnFile(long productionId, EtatRun run, Long score, Instant maintenant, long dejaSur) {
        List<BesoinRessource> besoins = source.ressources(run.jobId());
        long sur = dejaSur;
        for (int essai = 0; essai < 3; essai++) {
            ResultatReservation res = magasin.reserverRessources(productionId, run.id(), besoins, maintenant);
            switch (res.etat()) {
                case NON_ELIGIBLE -> {
                    return false;
                }
                case RESERVEE -> {
                    if (magasin.preparerReserve(productionId, run.id(), score, maintenant)) {
                        return true;
                    }
                    // compensation seulement si le run a été arrêté entre les deux scripts : sur une réplique concurrente il peut
                    // déjà être en file ou lancé avec ces mêmes jetons (la réservation est idempotente)
                    Optional<EtatRun> apres = magasin.run(productionId, run.id());
                    RunStatus st = apres.map(EtatRun::statut).orElse(null);
                    if (st == null || st == RunStatus.DONE_OK || st == RunStatus.DONE_KO || st == RunStatus.SKIPPED
                            || st == RunStatus.ABORTED) {
                        magasin.libererRessources(productionId, run.id());
                    }
                    return st == RunStatus.PENDING || st == RunStatus.RUNNING;
                }
                case REFUSEE -> {
                    if (res.ressourceId() == sur) {
                        return true; // déjà en attente de cette ressource
                    }
                    if (!magasin.mettreEnAttente(productionId, run.id(), res.ressourceId(), score, motifAttente(besoins, res))) {
                        return false;
                    }
                    sur = res.ressourceId();
                }
            }
        }
        return true;
    }

    private static String motifAttente(List<BesoinRessource> besoins, ResultatReservation res) {
        String nom = besoins.stream().filter(b -> b.ressourceId() == res.ressourceId()).map(BesoinRessource::nom)
                .findFirst().orElse(String.valueOf(res.ressourceId()));
        String motif = "en attente de la ressource " + nom + " (" + res.utilise() + "/" + res.capacite() + " utilisés)";
        return motif.length() <= 255 ? motif : motif.substring(0, 255);
    }

    /**
     * Run AGENT prêt : mis dans la file de SON agent (le run repasse dans la file de son agent à chaque retry échu), puis la
     * remise est réveillée. Sans agent connu, ou avec des ressources (lot 8), le run reste PENDING sans file.
     */
    private boolean preparerAgent(EtatProduction production, EtatRun run, Instant maintenant) {
        Long agent = source.agentDuJob(run.jobId());
        if (agent == null || !(magasin instanceof MagasinAgents agents)) {
            return pendingSansFile(production, run, "agent : lot 13");
        }
        if (source.aDesRessources(run.jobId())) {
            return pendingSansFile(production, run, "ressources : lot 8");
        }
        int priorite = Math.max(-PRIORITE_BORNE, Math.min(PRIORITE_BORNE, source.priorite(run.jobId())));
        long score = (PRIORITE_BORNE - priorite) * 1_000_000_000_000L + (maintenant.toEpochMilli() - ORIGINE_SCORE_MS);
        if (!agents.preparerPourAgent(production.id(), run.id(), score, agent, maintenant)) {
            return false;
        }
        if (remise != null) {
            remise.signaler(agent);
        }
        return true;
    }

    /** PENDING avec un motif, sans entrer dans une file : jamais pris, ne bloque pas la tête de file. */
    private boolean pendingSansFile(EtatProduction production, EtatRun run, String motif) {
        return magasin.transition(production.id(), run.id(), RunStatus.WAITING, RunStatus.PENDING,
                Map.of("motif", motif)) == ResultatTransition.FAITE;
    }

    /**
     * Démarre le lot de runs pris (un seul {@code WAIT} pour le lot) puis lance ceux dont le démarrage est acquitté : rien n'est
     * lancé sans acquittement.
     */
    private void lancerLot(RunExecutor executeur, List<Prise> prises) {
        List<ResultatDemarrage> resultats;
        try {
            resultats = magasin.demarrerLot(prises, clock.now());
        } catch (RuntimeException e) {
            // état incertain (des runs ont pu passer RUNNING) : remise en file retentée à chaque cycle jusqu'à une réponse
            if (entretien != null) {
                prises.forEach(p -> entretien.aRemettre(p.productionId(), p.runId()));
            }
            throw e;
        }
        // runs et productions du lot lus en deux appels (au lieu d'un aller-retour par run, en série, sur le fil du moteur)
        List<Integer> demarres = new ArrayList<>();
        for (int i = 0; i < prises.size(); i++) {
            if (resultats.get(i).issue() == ResultatDemarrage.Issue.DEMARRE) {
                demarres.add(i);
            }
        }
        Map<Long, EtatRun> etats = new HashMap<>();
        Map<Long, EtatProduction> productions = new HashMap<>();
        try {
            List<Optional<EtatRun>> lus = magasin.runsDe(demarres.stream()
                    .map(i -> new RefRun(prises.get(i).productionId(), prises.get(i).runId())).toList());
            for (int k = 0; k < demarres.size(); k++) {
                int i = demarres.get(k);
                lus.get(k).ifPresent(e -> etats.put(prises.get(i).runId(), e));
            }
            List<Long> ids = demarres.stream().map(i -> prises.get(i).productionId()).distinct().toList();
            List<Optional<EtatProduction>> lues = magasin.productionsDe(ids);
            for (int k = 0; k < ids.size(); k++) {
                final long id = ids.get(k);
                lues.get(k).ifPresent(p -> productions.put(id, p));
            }
        } catch (RuntimeException e) {
            log.warn("Lecture groupée du lot en échec ({}) : lectures run par run", e.toString());
            etats.clear();
            productions.clear();
        }
        suivreLesDemarres(prises, resultats, etats, productions);
        java.util.Queue<Lance> lances = new java.util.concurrent.ConcurrentLinkedQueue<>();
        // SUB_CHAIN en série : deux étapes d'un même lot peuvent viser la même fille (création ou adoption concurrente de la même
        // production, test deuxEtapesVisantLaMemeFilleLaPartagent) ; les autres types n'ont aucun état partagé entre runs
        int fils = executeur.type() == JobType.SUB_CHAIN ? 1 : Math.min(proprietes.getMoteur().getLancementThreads(), prises.size());
        if (fils <= 1) {
            for (int i = 0; i < prises.size(); i++) {
                lancerUne(executeur, prises.get(i), resultats.get(i), etats, productions, lances);
            }
            comptabiliser(lances);
            return;
        }
        // chaque lancement relit chaîne, étape et job (trois lectures postgres) : en série elles bornaient le moteur à ~400 runs/s
        java.util.concurrent.atomic.AtomicInteger suivant = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> travaux = new ArrayList<>(fils);
        for (int i = 0; i < fils; i++) {
            travaux.add(poolLancement().submit(() -> {
                int k;
                while ((k = suivant.getAndIncrement()) < prises.size()) {
                    lancerUne(executeur, prises.get(k), resultats.get(k), etats, productions, lances);
                }
            }));
        }
        for (java.util.concurrent.Future<?> t : travaux) {
            try {
                t.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException e) {
                log.error("Lancement parallèle en échec ({})", e.getCause().toString());
            }
        }
        comptabiliser(lances);
    }

    /** Run lancé : ses éléments pour la comptabilité, faite une fois le lot lancé. */
    private record Lance(Prise prise, ResultatDemarrage res, EtatRun etat, EtatProduction production) {
    }

    /**
     * Runs lancés du lot : un run que l'exécuteur a remis en file (pas de place) n'est ni compté ni mesuré. Les statuts sont lus
     * en une fois (un aller-retour par run, dans chaque fil de lancement, bornait le débit).
     */
    private void comptabiliser(java.util.Queue<Lance> lances) {
        if (lances.isEmpty()) {
            return;
        }
        List<Lance> liste = new ArrayList<>(lances);
        List<Optional<EtatRun>> apres;
        try {
            apres = magasin.runsDe(liste.stream().map(l -> new RefRun(l.prise().productionId(), l.prise().runId())).toList());
        } catch (RuntimeException e) {
            log.warn("Statuts du lot non relus ({}) : lancements comptés sans vérification", e.toString());
            apres = liste.stream().map(l -> Optional.<EtatRun>empty()).toList();
        }
        ObservateurRetardDemarrage observateur = observateurRetard;
        Instant maintenant = observateur != null ? clock.now() : null;
        long fenetreMs = proprietes.getMoteur().getContrePression().getFenetreMs();
        for (int i = 0; i < liste.size(); i++) {
            Lance l = liste.get(i);
            if (apres.get(i).isPresent() && apres.get(i).get().statut() == RunStatus.PENDING) {
                continue; // sans place l'exécuteur a remis le run en file (garde) : ni lancé ni compté
            }
            metrics.runDispatched();
            if (observateur != null && l.etat() != null && l.etat().type() != JobType.K8S_JOB) {
                // K8S_JOB exclu : il attend volontairement le quota scheduler.k8s.max-concurrent (spec #259)
                observateur.enregistrer(l.res().retardMs(), maintenant, fenetreMs);
            }
            if (sla != null && l.etat().tentative() == 1) {
                try {
                    SourceConfiguration.Contexte contexte = source.contexte(l.production().chaineId());
                    boolean tete = source.prerequis(l.production().chaineId(), l.production().versionChaine(), l.etat().etapeId()).isEmpty();
                    sla.enregistrerDemarrage(contexte.environnement(), contexte.chaine(), l.etat().type().name(), "planifie",
                            tete ? "tete" : "aval", l.res().retardMs());
                } catch (RuntimeException e) {
                    log.warn("Run {} : mesure du démarrage impossible ({})", l.prise().runId(), e.toString());
                }
            }
        }
    }

    private void lancerUne(RunExecutor executeur, Prise prise, ResultatDemarrage res, Map<Long, EtatRun> etats,
                           Map<Long, EtatProduction> productions, java.util.Queue<Lance> lances) {
        try {
            if (res.issue() == ResultatDemarrage.Issue.NON_ACQUITTE) {
                metrics.moteurNonAcquitte();
                log.warn("Run {} : démarrage non acquitté (WAIT), remis en file, rien n'est lancé", prise.runId());
            } else if (res.issue() == ResultatDemarrage.Issue.DEMARRE) {
                lancer(executeur, prise, res, etats.get(prise.runId()), productions.get(prise.productionId()), lances);
            } // PERDU : jeton ou statut différent, un autre a la main
        } catch (RuntimeException ex) {
            log.error("Run {} : lancement en échec ({})", prise.runId(), ex.toString());
        }
    }

    private volatile java.util.concurrent.ExecutorService poolLancement;

    private java.util.concurrent.ExecutorService poolLancement() {
        java.util.concurrent.ExecutorService p = poolLancement;
        if (p == null) {
            synchronized (this) {
                p = poolLancement;
                if (p == null) {
                    java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                    p = java.util.concurrent.Executors.newFixedThreadPool(proprietes.getMoteur().getLancementThreads(), r -> {
                        Thread t = new Thread(r, "moteur-lancement-" + n.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    });
                    poolLancement = p;
                }
            }
        }
        return p;
    }

    /** Inscrit l'échéance de perte des runs démarrés du lot (un seul appel au magasin) ; sans effet sur le lancement en cas d'échec. */
    private void suivreLesDemarres(List<Prise> prises, List<ResultatDemarrage> resultats, Map<Long, EtatRun> etats,
                                   Map<Long, EtatProduction> productions) {
        List<EtatRun> demarres = new ArrayList<>();
        try {
            for (int i = 0; i < prises.size(); i++) {
                if (resultats.get(i).issue() == ResultatDemarrage.Issue.DEMARRE) {
                    EtatRun lu = etats.get(prises.get(i).runId());
                    if (lu != null) {
                        demarres.add(lu);
                    } else {
                        magasin.run(prises.get(i).productionId(), prises.get(i).runId()).ifPresent(demarres::add);
                    }
                }
            }
            if (demarres.isEmpty()) {
                return;
            }
            // chaînes, étapes, jobs et ressources du lot : quelques requêtes groupées au lieu de cinq lectures par run ; par tranches
            // lues en parallèle (le jeu de jobs dépasse le cache : chaque lot est lu en base, et une seule requête de 1 600 jobs en
            // série sur le fil du moteur bornait le débit)
            Map<Long, Long> chaineDe = new HashMap<>();
            for (long production : demarres.stream().map(EtatRun::productionId).distinct().toList()) {
                EtatProduction lue = productions.get(production);
                if (lue != null) {
                    chaineDe.put(production, lue.chaineId());
                } else {
                    magasin.production(production).ifPresent(p -> chaineDe.put(production, p.chaineId()));
                }
            }
            int tranche = Math.max(1, proprietes.getMoteur().getPrechargementTranche());
            int fils = Math.min(proprietes.getMoteur().getLancementThreads(), (demarres.size() + tranche - 1) / tranche);
            if (fils <= 1) {
                precharger(demarres, chaineDe);
            } else {
                List<java.util.concurrent.Future<?>> travaux = new ArrayList<>();
                for (int i = 0; i < demarres.size(); i += tranche) {
                    List<EtatRun> part = demarres.subList(i, Math.min(demarres.size(), i + tranche));
                    travaux.add(poolLancement().submit(() -> precharger(part, chaineDe)));
                }
                for (java.util.concurrent.Future<?> t : travaux) {
                    try {
                        t.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (java.util.concurrent.ExecutionException e) {
                        log.warn("Préchargement d'une tranche en échec ({})", e.getCause().toString());
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Préchargement du lot en échec ({}) : lectures run par run", e.toString());
        }
        if (entretien == null) {
            return;
        }
        try {
            entretien.suivre(demarres);
        } catch (RuntimeException e) {
            log.error("Échéances de suivi du lot non inscrites ({}) : le balayage des orphelins reste le filet", e.toString());
        }
    }

    private void precharger(List<EtatRun> runs, Map<Long, Long> chaineDe) {
        java.util.Set<Long> chaines = new java.util.HashSet<>();
        for (EtatRun r : runs) {
            Long c = chaineDe.get(r.productionId());
            if (c != null) {
                chaines.add(c);
            }
        }
        source.preparerLot(chaines, runs.stream().map(EtatRun::etapeId).toList(), runs.stream().map(EtatRun::jobId).toList());
    }

    /** Lance un run dont le démarrage est acquitté. */
    private void lancer(RunExecutor executeur, Prise prise, ResultatDemarrage res, EtatRun etatLu, EtatProduction productionLue,
                        java.util.Queue<Lance> lances) {
        Optional<EtatProduction> production = productionLue != null ? Optional.of(productionLue) : magasin.production(prise.productionId());
        EtatRun etat;
        try {
            etat = etatLu != null ? etatLu : magasin.run(prise.productionId(), prise.runId()).orElseThrow();
            Run run = source.construireRun(production.orElseThrow(), etat);
            RunStateService.annoncerPreDemarre(prise.runId());
            executeur.dispatch(run);
        } catch (RuntimeException e) {
            log.error("Run {} : lancement impossible ({}), remis en file", prise.runId(), e.toString());
            try {
                magasin.remettreEnFile(prise.productionId(), prise.runId(), instance, clock.now());
            } catch (RuntimeException ex) {
                if (entretien != null) {
                    entretien.aRemettre(prise.productionId(), prise.runId()); // retenté à chaque cycle
                }
                throw ex;
            }
            return;
        } finally {
            RunStateService.oublierPreDemarre(prise.runId());
        }
        lances.add(new Lance(prise, res, etat, production.get())); // comptabilisé à la fin du lot
    }
}
