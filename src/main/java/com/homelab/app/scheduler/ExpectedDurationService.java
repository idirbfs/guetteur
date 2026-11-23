package com.homelab.app.scheduler;

import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.repository.RunRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * Durée prévue d'un job : moyenne des durées des {@code scheduler.duree-prevue.fenetre} ({@value #FENETRE} par défaut) derniers runs terminés en DONE_OK
 * (les plus récents d'abord, selon la date de fin). Absente tant qu'il y a moins de
 * {@code scheduler.duree-prevue.min-echantillons} ({@value #MIN_ECHANTILLONS} par défaut) échantillons exploitables.
 * <p>
 * Les runs forcés OK par un opérateur, ceux sans date de début ou de fin, et ceux dont la durée est
 * nulle ou négative (horloge reculée), ne sont pas des échantillons : ils sont écartés par la requête, avant la limite des 10.
 * La moyenne est arrondie à la seconde la plus proche (demi vers le haut).
 */
@Service
public class ExpectedDurationService {

    /** Valeur par défaut de {@code scheduler.duree-prevue.fenetre}. */
    public static final int FENETRE = 10;
    /** Valeur par défaut de {@code scheduler.duree-prevue.min-echantillons}. */
    public static final int MIN_ECHANTILLONS = 3;

    /** Résultat : {@code expectedSeconds} vide si pas assez d'échantillons ; {@code samples} = runs utilisés (0..10). */
    public record Stats(Optional<Long> expectedSeconds, int samples) {
    }

    private final RunRepository runRepository;
    private final SchedulerProperties.DureePrevue reglages;
    private final LecteurExecutions lecteur;

    public ExpectedDurationService(RunRepository runRepository, SchedulerProperties properties, LecteurExecutions lecteur) {
        this.runRepository = runRepository;
        this.reglages = properties.getDureePrevue();
        this.lecteur = lecteur;
    }

    public Optional<Long> expectedSeconds(Long jobId) {
        return stats(jobId).expectedSeconds();
    }

    public Stats stats(Long jobId) {
        List<Double> durees = lecteur.actif() ? dureesAvecLeMagasin(jobId)
                : runRepository.findRecentDurationsSeconds(jobId, PageRequest.of(0, reglages.getFenetre()));
        if (durees.size() < reglages.getMinEchantillons()) {
            return new Stats(Optional.empty(), durees.size());
        }
        double moyenne = durees.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        return new Stats(Optional.of(Math.round(moyenne)), durees.size());
    }

    /**
     * Mode redis : échantillons de l'archive (écartés si la production est dans le magasin, qui l'emporte) et du magasin
     * (runs terminés pas encore archivés), les plus récents d'abord (date de fin, puis id), au plus la fenêtre.
     */
    private List<Double> dureesAvecLeMagasin(Long jobId) {
        List<LecteurExecutions.EchantillonDuree> magasin = lecteur.echantillonsDuree(jobId);
        java.util.Set<Long> masquees = lecteur.idsDesProductions();
        record Echantillon(long runId, java.time.Instant debut, java.time.Instant fin) {
        }
        List<Echantillon> tous = new java.util.ArrayList<>();
        for (RunRepository.BornesDe b : runRepository.findRecentBornesDe(jobId,
                PageRequest.of(0, reglages.getFenetre() + magasin.size()))) {
            if (!masquees.contains(b.productionId())) {
                tous.add(new Echantillon(b.runId(), b.startedAt(), b.endedAt()));
            }
        }
        magasin.forEach(e -> tous.add(new Echantillon(e.runId(), e.debut(), e.fin())));
        tous.sort(java.util.Comparator.comparing(Echantillon::fin).reversed()
                .thenComparing(java.util.Comparator.comparingLong(Echantillon::runId).reversed()));
        return tous.stream().limit(reglages.getFenetre())
                .map(e -> java.time.Duration.between(e.debut(), e.fin()).toMillis() / 1000.0).toList();
    }
}
