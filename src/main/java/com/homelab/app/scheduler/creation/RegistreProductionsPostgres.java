package com.homelab.app.scheduler.creation;

import com.homelab.app.domain.*;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.SautEtapePrevuRepository;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/** Registre des productions en base PostgreSQL (mode par défaut), dans la transaction de l'appelant. */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "postgres", matchIfMissing = true)
public class RegistreProductionsPostgres implements RegistreProductions {

    private static final Logger log = LoggerFactory.getLogger(RegistreProductionsPostgres.class);

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final ChainStepRepository stepRepository;
    private final SautEtapePrevuRepository sautsPrevus;
    private final PublicateurTempsReel temps;
    private final SchedulerMetrics metrics;

    public RegistreProductionsPostgres(ProductionRepository productionRepository, RunRepository runRepository,
                                       ChainStepRepository stepRepository, SautEtapePrevuRepository sautsPrevus,
                                       PublicateurTempsReel temps, SchedulerMetrics metrics) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.stepRepository = stepRepository;
        this.sautsPrevus = sautsPrevus;
        this.temps = temps;
        this.metrics = metrics;
    }

    @Override
    public OptionalInt derniereOccurrence(long chaineId, LocalDate date) {
        return productionRepository.findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(chaineId, date)
                .map(p -> OptionalInt.of(p.getOccurrence())).orElseGet(OptionalInt::empty);
    }

    @Override
    public Optional<Production> derniere(long chaineId, LocalDate date) {
        return productionRepository.findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(chaineId, date);
    }

    @Override
    public Optional<Production> parId(long productionId) {
        return productionRepository.findById(productionId);
    }

    @Override
    public boolean chaineActive(long chaineId) {
        return productionRepository.existsByChainIdAndStatusIn(chaineId,
                List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING));
    }

    @Override
    public boolean existe(long chaineId, LocalDate date, int occurrence) {
        return productionRepository.findByChainIdAndDateProductionAndOccurrence(chaineId, date, occurrence).isPresent();
    }

    /** Crée la production (une par chaîne, date et occurrence, l'appelant a vérifié l'absence) et ses runs WAITING, un par étape active. */
    @Override
    public Production creer(Chain chain, LocalDate productionDate, int occurrence, Instant slot, Instant now) {
        Production production = new Production();
        if (slot.isAfter(now)) {
            production.setScheduledAt(slot); // création anticipée : aucun run ne démarre avant cet instant
            if (metrics != null) {
                metrics.productionAnticipee();
            }
        }
        production.setChain(chain);
        production.setDateProduction(productionDate);
        production.setOccurrence(occurrence);
        production.setStatus(ProductionStatus.PENDING);
        production.setStartedAt(null);
        production = productionRepository.save(production);

        // Une run par étape active (les étapes retirées ne sont pas copiées), à l'état WAITING
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            Run run = new Run();
            run.setProduction(production);
            run.setChainStep(step);
            run.setJob(step.getJob());
            run.setScheduledAt(slot);
            run.setStatus(RunStatus.WAITING);
            run.setAttempt(0);
            // un saut prévu vaut pour la date de production : il n'est consommé que par la première occurrence (rang 0)
            if (occurrence == 0 && sautsPrevus.consommer(step.getId(), productionDate) > 0) {
                // saut prévu par un opérateur pour cette date : le run naît sauté (compté comme terminé pour l'aval)
                run.setStatus(RunStatus.SKIPPED);
                run.setSkippedByOperator(true);
                run.setEndedAt(Instant.now());
                run.setFinEnregistreeLe(run.getEndedAt());
                run.setDetails("sauté par l'opérateur (saut prévu pour le " + productionDate + ")");
            }
            runRepository.save(run);
        }
        log.info("Production {} créée pour la chaîne {} (date de production {}, occurrence {})",
                production.getId(), chain.getId(), productionDate, occurrence);
        // un seul événement pour la production et ses runs WAITING (le client relit les runs), après le commit
        temps.publier(EvenementTempsReel.production(chain.getId(), production.getId(),
                ProductionStatus.PENDING.name(), null));
        return production;
    }
}
