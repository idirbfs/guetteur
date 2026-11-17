package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.RunRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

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
 * Seul le premier essai est mesuré ({@code attempt = 1}) : le délai d'un retry est une temporisation voulue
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
    private final ExpectedDurationService expectedDuration;
    private final long seuilMs;
    private final long retardMaxMs;

    @Autowired
    public MetriquesSla(MeterRegistry registry, RunRepository runRepository,
                        ChainDependencyRepository dependencyRepository, ExpectedDurationService expectedDuration,
                        @Value("${scheduler.metriques.sla-demarrage-ms:1000}") long seuilMs,
                        @Value("${scheduler.metriques.retard-max-ms:3600000}") long retardMaxMs) {
        this.registry = registry;
        this.runRepository = runRepository;
        this.dependencyRepository = dependencyRepository;
        this.expectedDuration = expectedDuration;
        this.seuilMs = seuilMs;
        this.retardMaxMs = retardMaxMs;
    }

    private static Duration[] secondes(double... valeurs) {
        Duration[] r = new Duration[valeurs.length];
        for (int i = 0; i < valeurs.length; i++) {
            r[i] = Duration.ofNanos((long) (valeurs[i] * 1_000_000_000L));
        }
        return r;
    }

    /**
     * À appeler une fois le run passé RUNNING (startedAt posé, attempt incrémenté). Ne lève jamais : une mesure ne doit
     * pas faire échouer une transition d'état.
     */
    public void demarrage(Long runId) {
        try {
            Run run = runRepository.findById(runId).orElse(null);
            if (run == null || run.getStartedAt() == null || run.getScheduledAt() == null
                    || run.getAttempt() == null || run.getAttempt() != 1 || run.getProduction() == null) {
                return;
            }
            Chain chain = run.getProduction().getChain();
            Instant eligible = run.getScheduledAt();
            boolean tete = true;
            if (run.getChainStep() != null && chain != null) {
                Set<Long> prerequis = new HashSet<>();
                dependencyRepository.dependancesLegeres(chain.getId()).stream()
                        .filter(d -> d.etapeId().equals(run.getChainStep().getId()) && !d.prerequisRetire())
                        .forEach(d -> prerequis.add(d.prerequisId()));
                tete = prerequis.isEmpty();
                for (Run autre : runRepository.findByProductionId(run.getProduction().getId())) {
                    if (autre.getChainStep() != null && prerequis.contains(autre.getChainStep().getId())
                            && autre.getEndedAt() != null && autre.getEndedAt().isAfter(eligible)) {
                        eligible = autre.getEndedAt();
                    }
                }
            }
            long retardMs = Math.max(0, Duration.between(eligible, run.getStartedAt()).toMillis());
            String origine = run.getProduction().getParentRunId() != null ? "sous_chaine"
                    : retardMs > retardMaxMs ? "reprise" : "planifie";
            enregistrerDemarrage(application(run, chain), nomChaine(chain), run.getJob().getType().name(), origine,
                    tete ? "tete" : "aval", retardMs);
        } catch (RuntimeException e) {
            log.warn("Mesure du retard de démarrage du run {} impossible", runId, e);
        }
    }

    /** Enregistrement pur (testable sans base) : histogramme, compteur de démarrages et compteur de dépassement du seuil. */
    public void enregistrerDemarrage(String application, String chaine, String type, String origine, String position,
                                     long retardMs) {
        Timer.builder("scheduler_run_retard_demarrage")
                .description("Retard de démarrage d'un run (premier essai) depuis son éligibilité, en secondes")
                .tags("application", application, "chaine", chaine, "type", type, "origine", origine,
                        "position", position)
                .serviceLevelObjectives(BUCKETS_RETARD)
                .register(registry).record(Duration.ofMillis(retardMs));
        Tags tags = Tags.of("application", application, "chaine", chaine, "origine", origine);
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

    /** À appeler après la terminaison d'un run (statut final posé, endedAt renseigné). Ne lève jamais. */
    public void termine(Long runId, RunStatus statut) {
        try {
            Run run = runRepository.findById(runId).orElse(null);
            if (run == null || run.getStartedAt() == null || run.getEndedAt() == null) {
                return;
            }
            long dureeMs = Math.max(0, Duration.between(run.getStartedAt(), run.getEndedAt()).toMillis());
            Chain chain = run.getProduction() == null ? null : run.getProduction().getChain();
            Long prevue = run.isForced() ? null : expectedDuration.expectedSeconds(run.getJob().getId()).orElse(null);
            enregistrerFin(application(run, chain), nomChaine(chain), run.getJob().getType().name(), statut.name(),
                    dureeMs, prevue == null ? null : prevue * 1000);
        } catch (RuntimeException e) {
            log.warn("Mesure de la durée du run {} impossible", runId, e);
        }
    }

    /** Enregistrement pur : durée (tous statuts) et dépassement de la durée prévue (si connue). */
    public void enregistrerFin(String application, String chaine, String type, String statut, long dureeMs,
                               Long prevueMs) {
        Timer.builder("scheduler_run_duree")
                .description("Durée d'exécution de la dernière tentative d'un run terminé, en secondes")
                .tags("application", application, "chaine", chaine, "type", type, "statut", statut)
                .serviceLevelObjectives(BUCKETS_DUREE)
                .register(registry).record(Duration.ofMillis(dureeMs));
        if (prevueMs != null) {
            Timer.builder("scheduler_run_depassement_fin")
                    .description("Dépassement de la durée prévue (durée réelle - prévue, borné à 0), en secondes")
                    .tags("application", application, "chaine", chaine, "type", type)
                    .serviceLevelObjectives(BUCKETS_DEPASSEMENT)
                    .register(registry).record(Duration.ofMillis(Math.max(0, dureeMs - prevueMs)));
        }
    }

    private static String application(Run run, Chain chain) {
        if (chain != null && chain.getApplication() != null) {
            return chain.getApplication().getCode();
        }
        return run.getJob().getApplication() == null ? "inconnue" : run.getJob().getApplication().getCode();
    }

    private static String nomChaine(Chain chain) {
        return chain == null ? "inconnue" : chain.getName();
    }
}
