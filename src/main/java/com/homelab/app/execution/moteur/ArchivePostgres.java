package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.ArchiveProductions;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Archive sur les tables {@code production} / {@code run} : couvre les productions d'avant la bascule. Seules les productions
 * closes sont rendues (une production encore {@code PENDING} ou {@code RUNNING} dans PostgreSQL n'est pas rechargeable).
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ArchivePostgres implements ArchiveProductions {

    private final ProductionRepository productions;
    private final RunRepository runs;

    public ArchivePostgres(ProductionRepository productions, RunRepository runs) {
        this.productions = productions;
        this.runs = runs;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ProductionArchivee> lire(long productionId) {
        Production p = productions.findById(productionId).filter(x -> ProductionStatus.TERMINAUX.contains(x.getStatus())).orElse(null);
        if (p == null) {
            return Optional.empty();
        }
        List<Run> lus = runs.findByProductionId(productionId);
        Set<Long> forces = new HashSet<>();
        List<EtatRun> etats = lus.stream().map(r -> {
            if (r.isForced()) {
                forces.add(r.getId());
            }
            return new EtatRun(r.getId(), productionId, r.getChainStep() == null ? 0 : r.getChainStep().getId(),
                    r.getJob().getId(), r.getJob().getType(), r.getStatus(), r.getAttempt() == null ? 0 : r.getAttempt(),
                    r.getStartedAt(), r.getEndedAt(), r.getInstanceId(), r.getExitCode(), r.getMotifAttente(),
                    r.isSkippedByOperator(), borner(r.getDetails()));
        }).toList();
        EtatProduction etat = new EtatProduction(productionId, p.getChain().getId(), p.getDateProduction(), p.getOccurrence(),
                p.getStatus(), p.getChain().getVersion() == null ? 0 : p.getChain().getVersion().intValue(), null);
        return Optional.of(new ProductionArchivee(etat, etats, p.isEnErreur(), p.getMessageErreur(), forces));
    }

    /** Le magasin refuse des détails de plus de {@link EtatRun#DETAILS_MAX} caractères : la fin est conservée. */
    private static String borner(String details) {
        return details == null || details.length() <= EtatRun.DETAILS_MAX ? details
                : details.substring(details.length() - EtatRun.DETAILS_MAX);
    }

    @Override
    @Transactional(readOnly = true)
    public OptionalLong productionDuRun(long runId) {
        return runs.findProductionIdById(runId).map(OptionalLong::of).orElse(OptionalLong.empty());
    }
}
