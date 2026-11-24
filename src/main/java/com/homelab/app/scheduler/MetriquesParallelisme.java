package com.homelab.app.scheduler;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.execution.lecture.LecteurPostgres;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Parallélisme du moteur pour Prometheus / Grafana : nombre de runs par type de job et par statut actif
 * ({@code scheduler_runs_en_cours{type,statut}}) et de productions actives ({@code scheduler_productions_en_cours{statut}}).
 * Relus en base toutes les {@code scheduler.metriques-ms} (5 s) : une requête groupée par job et statut, sans jointure sur
 * {@code job} (#147) ; le type de chaque job vient d'un cache mémoire (un type change rarement : au pire une courbe fausse
 * jusqu'au vidage horaire du cache). Toutes
 * les combinaisons sont publiées, même à 0, pour que les courbes redescendent à 0 au lieu de s'interrompre.
 */
@Component
@ConditionalOnProperty(name = "scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class MetriquesParallelisme {

    private static final Logger log = LoggerFactory.getLogger(MetriquesParallelisme.class);
    static final List<RunStatus> STATUTS_ACTIFS =
            List.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.HELD);
    static final List<ProductionStatus> STATUTS_PRODUCTION = List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING);

    private final RunRepository runRepository;
    private final JobRepository jobRepository;
    private final Map<Long, JobType> typesDesJobs = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long cacheVideLe = System.nanoTime();
    private final ProductionRepository productionRepository;
    private final MultiGauge runs;
    private final MultiGauge productions;
    private final LecteurExecutions lecteur;

    public MetriquesParallelisme(MeterRegistry registry, RunRepository runRepository, JobRepository jobRepository,
                                 ProductionRepository productionRepository) {
        this(registry, runRepository, jobRepository, productionRepository, new LecteurPostgres());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MetriquesParallelisme(MeterRegistry registry, RunRepository runRepository, JobRepository jobRepository,
                                 ProductionRepository productionRepository, LecteurExecutions lecteur) {
        this.lecteur = lecteur;
        this.runRepository = runRepository;
        this.jobRepository = jobRepository;
        this.productionRepository = productionRepository;
        this.runs = MultiGauge.builder("scheduler_runs_en_cours")
                .description("Runs non terminés par type de job et statut (RUNNING = exécutions simultanées)")
                .register(registry);
        this.productions = MultiGauge.builder("scheduler_productions_en_cours")
                .description("Productions non terminées par statut")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${scheduler.metriques-ms:5000}", initialDelay = 10000)
    public void rafraichir() {
        try {
            Map<JobType, Map<RunStatus, Long>> comptes = new EnumMap<>(JobType.class);
            Map<ProductionStatus, Long> parStatut = new EnumMap<>(ProductionStatus.class);
            long runsEnCoursTous = -1;
            if (lecteur.actif()) {
                // mode redis : compteurs O(1) du magasin (jamais de parcours des productions : à 14 000 productions actives il
                // bloquait Redis une seconde par lecture). RUNNING toutes natures confondues sous type=TOUS ; WAITING non suivi.
                LecteurExecutions.Comptes c = lecteur.comptes().orElseThrow();
                c.enFile().forEach((t, n) -> comptes.computeIfAbsent(t, k -> new EnumMap<>(RunStatus.class)).put(RunStatus.PENDING, n));
                runsEnCoursTous = c.enCours();
                parStatut.put(ProductionStatus.RUNNING, c.productionsActives());
            } else {
                List<Object[]> parJob = runRepository.compterActifsParJobEtStatut(STATUTS_ACTIFS);
                resoudreLesTypes(parJob);
                for (Object[] ligne : parJob) {
                    JobType type = typesDesJobs.get((Long) ligne[0]);
                    if (type != null) {
                        comptes.computeIfAbsent(type, t -> new EnumMap<>(RunStatus.class))
                                .merge((RunStatus) ligne[1], (Long) ligne[2], Long::sum);
                    }
                }
                for (Object[] ligne : productionRepository.compterParStatut(STATUTS_PRODUCTION)) {
                    parStatut.put((ProductionStatus) ligne[0], (Long) ligne[1]);
                }
            }
            List<MultiGauge.Row<?>> lignesRuns = new ArrayList<>();
            for (JobType type : JobType.values()) {
                for (RunStatus statut : STATUTS_ACTIFS) {
                    long n = comptes.getOrDefault(type, Map.of()).getOrDefault(statut, 0L);
                    lignesRuns.add(MultiGauge.Row.of(Tags.of("type", type.name(), "statut", statut.name()), n));
                }
            }
            if (runsEnCoursTous >= 0) {
                lignesRuns.add(MultiGauge.Row.of(Tags.of("type", "TOUS", "statut", RunStatus.RUNNING.name()), runsEnCoursTous));
            }
            runs.register(lignesRuns, true);

            List<MultiGauge.Row<?>> lignesProductions = new ArrayList<>();
            for (ProductionStatus statut : STATUTS_PRODUCTION) {
                lignesProductions.add(MultiGauge.Row.of(Tags.of("statut", statut.name()), parStatut.getOrDefault(statut, 0L)));
            }
            productions.register(lignesProductions, true);
        } catch (RuntimeException e) {
            log.warn("Métriques de parallélisme non rafraîchies : {}", e.getMessage());
        }
    }

    /** Complète le cache des types pour les jobs inconnus (par lots de 1 000) ; vidé toutes les heures. */
    private void resoudreLesTypes(List<Object[]> parJob) {
        if (System.nanoTime() - cacheVideLe > java.util.concurrent.TimeUnit.HOURS.toNanos(1)) {
            typesDesJobs.clear();
            cacheVideLe = System.nanoTime();
        }
        java.util.Set<Long> manquants = new java.util.LinkedHashSet<>();
        for (Object[] ligne : parJob) {
            Long id = (Long) ligne[0];
            if (!typesDesJobs.containsKey(id)) {
                manquants.add(id);
            }
        }
        List<Long> inconnus = new ArrayList<>(manquants);
        for (int i = 0; i < inconnus.size(); i += 1000) {
            for (Object[] l : jobRepository.typesDe(inconnus.subList(i, Math.min(inconnus.size(), i + 1000)))) {
                typesDesJobs.put((Long) l[0], (JobType) l[1]);
            }
        }
    }
}
