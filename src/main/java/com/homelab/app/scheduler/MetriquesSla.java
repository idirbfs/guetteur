package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.DependanceLegere;
import jakarta.annotation.PreDestroy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Métriques métier de SLA d'ordonnancement (mesure seule, aucun effet sur le moteur).
 *
 * <p><b>Retard de démarrage</b> ({@code scheduler_run_retard_demarrage_seconds}) : délai entre le moment où le run
 * « aurait dû » partir et son passage réel en RUNNING (donc latence du tick de 30 s, attente de ressources, de
 * worker ou d'agent comprises). Instant de référence :
 * <ul>
 *   <li>étape de tête (aucun prédécesseur actif) : {@code scheduledAt}, le créneau du déclencheur ;</li>
 *   <li>étape en aval : le plus tardif entre {@code scheduledAt} et la fin du dernier prédécesseur de la même
 *       production — le run est devenu éligible à ce moment, l'attente des prédécesseurs n'est pas un retard
 *       d'ordonnancement. Tag {@code position=tete|aval}.</li>
 * </ul>
 * <b>L'attente de jetons de ressources est exclue</b> : l'instant de référence est en outre repoussé au dernier
 * {@code ressource_jeton.acquis_le} du run (jetons pris par le moteur avant le lancement). Un run qui attend une
 * ressource occupée n'est donc pas en retard d'ordonnancement ; un run sans ressource est inchangé.
 * La mesure des paquets (CAS par lot) est faite hors du fil critique : après le commit, sur un exécuteur dédié à file
 * bornée, jamais bloquant ; une mesure refusée (file pleine) est comptée dans {@code scheduler_sla_mesures_perdues_total}.
 * Les données qui peuvent changer ensuite (jetons rendus à la sortie, {@code startedAt}) sont lues avant et passées à la
 * mesure : un job court qui termine avant elle est mesuré comme les autres.
 *
 * <p>Seul le premier essai est mesuré ({@code attempt = 1}) : le délai d'un retry est une temporisation voulue
 * (backoff), pas un retard du moteur ; il est exclu.
 *
 * <p>Tag {@code origine} : {@code sous_chaine} (production fille d'un run parent), {@code reprise} (retard au-delà de
 * {@code scheduler.metriques.retard-max-ms} : reprise opérateur, relance ou rattrapage, dont {@code scheduledAt}
 * ancien ne mesure pas un retard d'ordonnancement), sinon {@code planifie}. Un lancement manuel
 * ({@code Engine.fire}) pose {@code scheduledAt = maintenant} et n'est pas distinguable d'un créneau : il compte en
 * {@code planifie} avec un retard proche de 0.
 *
 * <p><b>Dépassement de fin</b> : durée réelle de la tentative moins durée prévue
 * ({@link ExpectedDurationService}, calculée à la terminaison, donc incluant ce run s'il est DONE_OK), bornée à
 * {@code >= 0} (0 = dans les temps) ; absent si la durée prévue est inconnue.
 */
@Component
public class MetriquesSla {

    private static final Logger log = LoggerFactory.getLogger(MetriquesSla.class);

    static final Duration[] BUCKETS_RETARD = secondes(0.05, 0.1, 0.25, 0.5, 0.75, 1, 1.5, 2, 3, 5, 10, 30, 60, 300);
    static final Duration[] BUCKETS_DEPASSEMENT = secondes(1, 5, 10, 30, 60, 300, 900, 3600);
    static final Duration[] BUCKETS_DUREE = secondes(1, 5, 15, 30, 60, 300, 900, 1800, 3600, 7200);

    private final MeterRegistry registry;
    private final RunRepository runRepository;
    private final ChainDependencyRepository dependencyRepository;

    /** Graphe des dépendances en cache (#158) ; absent (moteur construit à la main dans les tests) = lecture directe. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.run.GrapheDesChaines graphe;
    private final ExpectedDurationService expectedDuration;
    private final RessourceJetonRepository jetons;
    private final long seuilMs;
    private final long retardMaxMs;
    /** Exécuteur dédié de la mesure des paquets : un fil, file bornée, refus si pleine (jamais d'attente de l'appelant). */
    private final ThreadPoolExecutor executeur;
    /** Taille par défaut de la file de mesure (constructeur des tests). */
    static final int FILE_PAR_DEFAUT = 256;

    /** Un run passé RUNNING (premier essai) : instant posé au CAS et dernier jeton acquis, lus avant toute terminaison. */
    public record Demarrage(Long runId, Instant demarreLe, Instant acquisLe) {
    }

    @Autowired
    public MetriquesSla(MeterRegistry registry, RunRepository runRepository,
                        ChainDependencyRepository dependencyRepository, ExpectedDurationService expectedDuration,
                        RessourceJetonRepository jetons, org.springframework.jdbc.core.JdbcTemplate jdbc,
                        SchedulerProperties properties) {
        this(registry, runRepository, dependencyRepository, expectedDuration, jetons, jdbc,
                properties.getMetriques().getSlaDemarrageMs(), properties.getMetriques().getRetardMaxMs(),
                properties.getMetriques().getSlaFile());
    }

    private MetriquesSla(MeterRegistry registry, RunRepository runRepository,
                         ChainDependencyRepository dependencyRepository, ExpectedDurationService expectedDuration,
                         RessourceJetonRepository jetons, org.springframework.jdbc.core.JdbcTemplate jdbc,
                         long seuilMs, long retardMaxMs, int file) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.executeur = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, file)), r -> {
                    Thread t = new Thread(r, "sla-mesure");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.runRepository = runRepository;
        this.dependencyRepository = dependencyRepository;
        this.expectedDuration = expectedDuration;
        this.jetons = jetons;
        this.seuilMs = seuilMs;
        this.retardMaxMs = retardMaxMs;
    }

    /** Sans lecture des jetons (tests unitaires de l'enregistrement pur). */
    public MetriquesSla(MeterRegistry registry, RunRepository runRepository,
                        ChainDependencyRepository dependencyRepository, ExpectedDurationService expectedDuration,
                        long seuilMs, long retardMaxMs) {
        this(registry, runRepository, dependencyRepository, expectedDuration, null, null, seuilMs, retardMaxMs, FILE_PAR_DEFAUT);
    }

    /**
     * Fil des mesures de fin de run (durée, dépassement), séparé de celui des démarrages : il ne doit jamais faire perdre
     * de mesure SLA de démarrage en remplissant leur file (#148).
     */
    private final ThreadPoolExecutor executeurFins = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8192), r -> {
                Thread t = new Thread(r, "sla-fins");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());

    @PreDestroy
    void arreter() {
        executeurFins.shutdownNow();
        executeur.shutdownNow();
    }

    private static Duration[] secondes(double... valeurs) {
        Duration[] r = new Duration[valeurs.length];
        for (int i = 0; i < valeurs.length; i++) {
            r[i] = Duration.ofNanos((long) (valeurs[i] * 1_000_000_000L));
        }
        return r;
    }

    /**
     * À appeler une fois le run passé RUNNING (startedAt posé, attempt incrémenté), de façon synchrone (chemin
     * unitaire). Ne lève jamais : une mesure ne doit pas faire échouer une transition d'état.
     */
    public void demarrage(Long runId) {
        try {
            Run run = runRepository.findById(runId).orElse(null);
            if (run == null || run.getStartedAt() == null || run.getAttempt() == null || run.getAttempt() != 1) {
                return;
            }
            mesurer(List.of(new Demarrage(runId, run.getStartedAt(), acquisDesRuns(List.of(runId)).get(runId))));
        } catch (RuntimeException e) {
            log.warn("Mesure du retard de démarrage du run {} impossible", runId, e);
        }
    }

    /** Dernier {@code acquis_le} par run, en UNE requête ; vide sans jetons. À lire AVANT que les jetons soient rendus. */
    public Map<Long, Instant> acquisDesRuns(Collection<Long> runIds) {
        Map<Long, Instant> r = new HashMap<>();
        if (jetons == null || runIds.isEmpty()) {
            return r;
        }
        for (Object[] l : jetons.dernierAcquisParRun(runIds)) {
            r.put((Long) l[0], (Instant) l[1]);
        }
        return r;
    }

    /**
     * Mesure un paquet de démarrages APRÈS le commit de la transaction courante (ou tout de suite sans transaction),
     * hors du fil appelant : file bornée, jamais bloquant ; file pleine ⇒ mesures perdues et comptées.
     */
    public void mesurerApresCommit(List<Demarrage> demarrages) {
        if (demarrages.isEmpty()) {
            return;
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            soumettre(demarrages);
                        }
                    });
        } else {
            soumettre(demarrages);
        }
    }

    private void soumettre(List<Demarrage> demarrages) {
        try {
            executeur.execute(() -> mesurer(demarrages));
        } catch (RejectedExecutionException e) {
            Counter.builder("scheduler_sla_mesures_perdues_total")
                    .description("Mesures de SLA de démarrage abandonnées (file de mesure pleine ou arrêt)")
                    .register(registry).increment(demarrages.size());
            log.debug("File de mesure du SLA pleine : {} mesure(s) perdue(s)", demarrages.size());
        }
    }

    /** Attend que les mesures déjà soumises soient faites (tests et arrêt) ; faux si le délai est dépassé. */
    public boolean attendreMesures(Duration delai) {
        try {
            Future<?> f = executeur.submit(() -> { });
            f.get(delai.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException | ExecutionException | RejectedExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Mesure un paquet : runs, dépendances des chaînes et fins des étapes des productions chargés en quelques requêtes
     * (par paquet, pas par run). Ne lève jamais.
     */
    public void mesurer(List<Demarrage> demarrages) {
        try {
            Map<Long, Demarrage> parRun = new HashMap<>();
            demarrages.forEach(d -> parRun.put(d.runId(), d));
            List<Run> runs = runRepository.pourMesureSla(parRun.keySet());
            Set<Long> chaines = new HashSet<>();
            Set<Long> productions = new HashSet<>();
            for (Run r : runs) {
                if (r.getChainStep() != null && r.getProduction().getChain() != null) {
                    chaines.add(r.getProduction().getChain().getId());
                    productions.add(r.getProduction().getId());
                }
            }
            // chaîne -> étape -> prérequis actifs
            Map<Long, Map<Long, Set<Long>>> prerequis = new HashMap<>();
            if (!chaines.isEmpty()) {
                for (DependanceLegere d : (graphe != null ? graphe.dependancesDesChaines(chaines) : dependencyRepository.dependancesLegeresDesChaines(chaines))) {
                    if (!d.prerequisRetire()) {
                        prerequis.computeIfAbsent(d.chaineId(), k -> new HashMap<>())
                                .computeIfAbsent(d.etapeId(), k -> new HashSet<>()).add(d.prerequisId());
                    }
                }
            }
            // production -> étape -> fin la plus tardive
            Map<Long, Map<Long, Instant>> fins = new HashMap<>();
            if (!productions.isEmpty()) {
                for (Object[] l : runRepository.finsParEtape(productions)) {
                    fins.computeIfAbsent((Long) l[0], k -> new HashMap<>()).merge((Long) l[1], (Instant) l[2],
                            (x, y) -> x.isAfter(y) ? x : y);
                }
            }
            Map<Long, Instant> liberees = liberationsParLiens(runs, prerequis);
            List<Object[]> retards = new java.util.ArrayList<>();
            for (Run run : runs) {
                try {
                    Long retard = mesurerUn(run, parRun.get(run.getId()), prerequis, fins,
                            liberees.get(run.getProduction().getId()));
                    if (retard != null) {
                        retards.add(new Object[]{retard, run.getId()});
                    }
                } catch (RuntimeException e) {
                    log.warn("Mesure du retard de démarrage du run {} impossible", run.getId(), e);
                }
            }
            persisterRetards(retards);
        } catch (RuntimeException e) {
            log.warn("Mesure du retard de démarrage d'un paquet de {} runs impossible", demarrages.size(), e);
        }
    }

    /** Écriture JDBC du retard sur les runs (nulle dans les tests qui construisent la classe à la main). */
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    /**
     * Retards du paquet écrits sur les runs ({@code run.retard_ms}, page Runs) en une mise à jour groupée, hors de la
     * transaction de démarrage. Ne lève jamais : une mesure non écrite ne manque qu'à la liste et aux cumuls.
     */
    private void persisterRetards(List<Object[]> retards) {
        if (jdbc == null || retards.isEmpty()) {
            return;
        }
        try {
            // UNE instruction (donc un commit) par paquet de 500 : batchUpdate en autocommit validait chaque ligne à part,
            // soit une écriture synchrone du journal par run (0,9 ms par UPDATE à 200 000 jobs, #147)
            for (int i = 0; i < retards.size(); i += 500) {
                List<Object[]> paquet = retards.subList(i, Math.min(retards.size(), i + 500));
                StringBuilder sql = new StringBuilder("update run set retard_ms = case id");
                List<Object> valeurs = new java.util.ArrayList<>(paquet.size() * 3);
                for (Object[] r : paquet) {
                    sql.append(" when ? then ?");
                    valeurs.add(r[1]);
                    valeurs.add(r[0]);
                }
                sql.append(" end where id in (").append(String.join(",", java.util.Collections.nCopies(paquet.size(), "?")))
                        .append(')');
                for (Object[] r : paquet) {
                    valeurs.add(r[1]);
                }
                jdbc.update(sql.toString(), valeurs.toArray());
            }
        } catch (RuntimeException e) {
            log.warn("Retards de démarrage non écrits sur {} run(s) ({})", retards.size(), e.getClass().getSimpleName());
        }
    }

    /** @return le retard mesuré (ms), nul s'il n'est pas mesurable ou s'il s'agit d'une reprise */
    /** Barrière des liens (#148) : absente (tests à la main) = pas de correction. */
    @Autowired(required = false)
    private com.homelab.app.repository.ChainLinkRepository linkRepository;
    @Autowired(required = false)
    private com.homelab.app.repository.ProductionRepository productionRepository;

    /**
     * Instant où la barrière des liens a libéré chaque production d'une application dépendante (#148) : la fin la plus
     * tardive de ses productions sources de même date (même rang d'occurrence au plus). Sa production est créée en même
     * temps que celle de sa source, mais ses runs de tête ne peuvent partir qu'à sa fin : cette attente n'est pas un retard
     * d'ordonnancement. Seules les productions ayant un run de tête dans le paquet sont lues.
     */
    private Map<Long, Instant> liberationsParLiens(List<Run> runs, Map<Long, Map<Long, Set<Long>>> prerequis) {
        Map<Long, Instant> liberees = new HashMap<>();
        if (linkRepository == null || productionRepository == null) {
            return liberees;
        }
        Map<Long, com.homelab.app.domain.Production> productions = new HashMap<>();
        for (Run r : runs) {
            Chain c = r.getProduction().getChain();
            if (c == null || r.getChainStep() == null || r.getProduction().getParentRunId() != null) {
                continue;
            }
            boolean tete = prerequis.getOrDefault(c.getId(), Map.of()).getOrDefault(r.getChainStep().getId(), Set.of()).isEmpty();
            if (tete) {
                productions.putIfAbsent(r.getProduction().getId(), r.getProduction());
            }
        }
        if (productions.isEmpty()) {
            return liberees;
        }
        Set<Long> chaines = new HashSet<>();
        productions.values().forEach(p -> chaines.add(p.getChain().getId()));
        Map<Long, List<Long>> sources = new HashMap<>();
        for (com.homelab.app.domain.ChainLink l : linkRepository.findByToChainIdIn(chaines)) {
            sources.computeIfAbsent(l.getToChainId(), k -> new java.util.ArrayList<>()).add(l.getFromChainId());
        }
        for (com.homelab.app.domain.Production p : productions.values()) {
            List<Long> de = sources.get(p.getChain().getId());
            if (de == null) {
                continue;
            }
            Instant plusTard = null;
            for (Long source : de) {
                Instant fin = productionRepository
                        .findFirstByChainIdAndDateProductionAndOccurrenceLessThanEqualOrderByOccurrenceDesc(source,
                                p.getDateProduction(), p.getOccurrence())
                        .map(com.homelab.app.domain.Production::getEndedAt).orElse(null);
                if (fin != null && (plusTard == null || fin.isAfter(plusTard))) {
                    plusTard = fin;
                }
            }
            if (plusTard != null) {
                liberees.put(p.getId(), plusTard);
            }
        }
        return liberees;
    }

    private Long mesurerUn(Run run, Demarrage d, Map<Long, Map<Long, Set<Long>>> prerequis,
                           Map<Long, Map<Long, Instant>> fins) {
        return mesurerUn(run, d, prerequis, fins, null);
    }

    private Long mesurerUn(Run run, Demarrage d, Map<Long, Map<Long, Set<Long>>> prerequis,
                           Map<Long, Map<Long, Instant>> fins, Instant libereeParLiens) {
        if (d == null || d.demarreLe() == null || run.getScheduledAt() == null || run.getProduction() == null) {
            return null;
        }
        Chain chain = run.getProduction().getChain();
        Instant eligible = run.getScheduledAt();
        boolean tete = true;
        if (run.getChainStep() != null && chain != null) {
            Set<Long> pre = prerequis.getOrDefault(chain.getId(), Map.of())
                    .getOrDefault(run.getChainStep().getId(), Set.of());
            tete = pre.isEmpty();
            Map<Long, Instant> finsProd = fins.getOrDefault(run.getProduction().getId(), Map.of());
            for (Long p : pre) {
                Instant fin = finsProd.get(p);
                if (fin != null && fin.isAfter(eligible)) {
                    eligible = fin;
                }
            }
        }
        // l'attente de la barrière des liens n'est pas un retard d'ordonnancement (#148)
        if (tete && libereeParLiens != null && libereeParLiens.isAfter(eligible)) {
            eligible = libereeParLiens;
        }
        // l'attente de jetons de ressources n'est pas un retard d'ordonnancement
        if (d.acquisLe() != null && d.acquisLe().isAfter(eligible)) {
            eligible = d.acquisLe();
        }
        long retardMs = Math.max(0, Duration.between(eligible, d.demarreLe()).toMillis());
        String origine = run.getProduction().getParentRunId() != null ? "sous_chaine"
                : retardMs > retardMaxMs ? "reprise" : "planifie";
        enregistrerDemarrage(environnement(chain), nomChaine(chain), run.getJob().getType().name(), origine,
                tete ? "tete" : "aval", retardMs);
        return "reprise".equals(origine) ? null : retardMs;
    }

    /** Enregistrement pur (testable sans base) : histogramme, compteur de démarrages et compteur de dépassement du seuil. */
    public void enregistrerDemarrage(String environnement, String chaine, String type, String origine, String position,
                                     long retardMs) {
        Timer.builder("scheduler_run_retard_demarrage")
                .description("Retard de démarrage d'un run (premier essai) depuis son éligibilité, en secondes")
                // sans étiquette « chaine » : 15 buckets x chaînes x environnements x répliques (167 000 séries actives) rendaient
                // Prometheus et Grafana inutilisables ; le détail par chaîne reste sur scheduler_sla_*_total
                .tags("environnement", environnement, "type", type, "origine", origine, "position", position)
                .serviceLevelObjectives(BUCKETS_RETARD)
                .register(registry).record(Duration.ofMillis(retardMs));
        Tags tags = Tags.of("environnement", environnement, "chaine", chaine, "origine", origine);
        Counter.builder("scheduler_sla_demarrages_total")
                .description("Runs démarrés (premier essai) mesurés pour le SLA de démarrage")
                .tags(tags).register(registry).increment();
        Counter depasse = Counter.builder("scheduler_sla_depasse_total")
                .description("Runs démarrés au-delà du seuil scheduler.metriques.sla-demarrage-ms")
                .tags(tags).register(registry);
        if (retardMs > seuilMs) {
            depasse.increment();
        }
    }

    /** Fins en attente de mesure ({@code runId, statut}) : drainées par paquets sur le fil {@code sla-fins} (#147). */
    private final java.util.concurrent.ConcurrentLinkedQueue<Object[]> finsAMesurer = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicInteger nbFinsAMesurer = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean mesureFinsPlanifiee = new java.util.concurrent.atomic.AtomicBoolean();
    /**
     * Durée prévue par job (moyenne des 10 derniers succès), gardée 15 min : un job cyclique tourne toutes les 1 à 4 min, une
     * durée de 60 s ne servait presque jamais (932 000 lectures en 30 min à 200 000 jobs). Borne : 300 000 jobs.
     */
    private final Map<Long, Object[]> dureesPrevues = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@link #termine} sur le fil de mesure (file bornée à 8 192, jamais d'attente ; file pleine = mesure ignorée), #148.
     * Les fins sont mesurées par paquets de 500 : une requête de projection par paquet au lieu d'une relecture complète
     * du run (6 jointures) et d'une requête de durée prévue par fin (#147).
     */
    public void terminePlusTard(Long runId, RunStatus statut) {
        if (nbFinsAMesurer.incrementAndGet() > 8192) {
            nbFinsAMesurer.decrementAndGet();
            return; // mesure perdue plutôt que de ralentir l'écriture des fins
        }
        finsAMesurer.add(new Object[]{runId, statut});
        planifierMesureDesFins();
    }

    private void planifierMesureDesFins() {
        if (!mesureFinsPlanifiee.compareAndSet(false, true)) {
            return;
        }
        try {
            executeurFins.execute(this::mesurerLesFins);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            mesureFinsPlanifiee.set(false); // arrêt en cours
        }
    }

    private void mesurerLesFins() {
        try {
            while (true) {
                Map<Long, RunStatus> paquet = new java.util.LinkedHashMap<>();
                Object[] f;
                while (paquet.size() < 500 && (f = finsAMesurer.poll()) != null) {
                    nbFinsAMesurer.decrementAndGet();
                    paquet.put((Long) f[0], (RunStatus) f[1]);
                }
                if (paquet.isEmpty()) {
                    return;
                }
                termineLot(paquet);
            }
        } finally {
            mesureFinsPlanifiee.set(false);
            if (!finsAMesurer.isEmpty()) {
                planifierMesureDesFins();
            }
        }
    }

    /** À appeler après la terminaison d'un run (statut final posé, endedAt renseigné). Ne lève jamais. */
    public void termine(Long runId, RunStatus statut) {
        termineLot(Map.of(runId, statut));
    }

    /** Durée et dépassement de chaque run terminé du paquet, lus en une requête. Ne lève jamais. */
    void termineLot(Map<Long, RunStatus> paquet) {
        try {
            String marques = String.join(",", java.util.Collections.nCopies(paquet.size(), "?"));
            jdbc.query("select r.id, r.started_at, r.ended_at, r.forced, r.job_id, j.type, c.name, e.code from run r"
                            + " join job j on j.id = r.job_id left join production p on p.id = r.production_id"
                            + " left join chain c on c.id = p.chain_id left join environment e on e.id = c.environment_id"
                            + " where r.id in (" + marques + ")",
                    rs -> {
                        java.sql.Timestamp debut = rs.getTimestamp(2);
                        java.sql.Timestamp fin = rs.getTimestamp(3);
                        if (debut == null || fin == null) {
                            return;
                        }
                        long dureeMs = Math.max(0, fin.getTime() - debut.getTime());
                        Long prevue = rs.getBoolean(4) ? null : dureePrevue(rs.getLong(5));
                        String chaine = rs.getString(7);
                        String environnement = chaine == null || rs.getString(8) == null ? "inconnue" : rs.getString(8);
                        enregistrerFin(environnement, chaine == null ? "inconnue" : chaine, rs.getString(6),
                                paquet.get(rs.getLong(1)).name(), dureeMs, prevue == null ? null : prevue * 1000);
                    }, paquet.keySet().toArray());
        } catch (RuntimeException e) {
            log.warn("Mesure de la durée de {} runs impossible", paquet.size(), e);
        }
    }

    private Long dureePrevue(long jobId) {
        long maintenant = System.nanoTime();
        Object[] entree = dureesPrevues.get(jobId);
        if (entree != null && maintenant < (Long) entree[1]) {
            return (Long) entree[0];
        }
        if (dureesPrevues.size() > 300_000) {
            dureesPrevues.clear();
        }
        Long prevue = expectedDuration.expectedSeconds(jobId).orElse(null);
        dureesPrevues.put(jobId, new Object[]{prevue, maintenant + TimeUnit.MINUTES.toNanos(15)});
        return prevue;
    }

    /** Enregistrement pur : durée (tous statuts) et dépassement de la durée prévue (si connue). */
    public void enregistrerFin(String environnement, String chaine, String type, String statut, long dureeMs,
                               Long prevueMs) {
        Timer.builder("scheduler_run_duree")
                .description("Durée d'exécution de la dernière tentative d'un run terminé, en secondes")
                .tags("environnement", environnement, "chaine", chaine, "type", type, "statut", statut)
                .serviceLevelObjectives(BUCKETS_DUREE)
                .register(registry).record(Duration.ofMillis(dureeMs));
        if (prevueMs != null) {
            Timer.builder("scheduler_run_depassement_fin")
                    .description("Dépassement de la durée prévue (durée réelle - prévue, borné à 0), en secondes")
                    .tags("environnement", environnement, "chaine", chaine, "type", type)
                    .serviceLevelObjectives(BUCKETS_DEPASSEMENT)
                    .register(registry).record(Duration.ofMillis(Math.max(0, dureeMs - prevueMs)));
        }
    }

    private static String environnement(Chain chain) {
        if (chain != null && chain.getEnvironmentCode() != null) {
            return chain.getEnvironmentCode();
        }
        return "inconnue";
    }

    private static String nomChaine(Chain chain) {
        return chain == null ? "inconnue" : chain.getName();
    }
}
