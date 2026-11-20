package com.homelab.app.scheduler;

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

    public ExpectedDurationService(RunRepository runRepository, SchedulerProperties properties) {
        this.runRepository = runRepository;
        this.reglages = properties.getDureePrevue();
    }

    public Optional<Long> expectedSeconds(Long jobId) {
        return stats(jobId).expectedSeconds();
    }

    public Stats stats(Long jobId) {
        List<Double> durees = runRepository.findRecentDurationsSeconds(jobId, PageRequest.of(0, reglages.getFenetre()));
        if (durees.size() < reglages.getMinEchantillons()) {
            return new Stats(Optional.empty(), durees.size());
        }
        double moyenne = durees.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        return new Stats(Optional.of(Math.round(moyenne)), durees.size());
    }
}
