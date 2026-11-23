package com.homelab.app.execution.moteur;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Garde de lancement et fins des runs du magasin (mode redis), appelée par {@code RunStateService} à la place de ses accès
 * postgres : rien n'est écrit dans la table {@code run}. La correspondance run -> production est mémorisée par le moteur
 * au lancement (le magasin range les runs par production).
 *
 * <p>Les fins (succès, échec, lot) sont le lot 5 : elles sont journalisées et comptées
 * ({@code scheduler_moteur_fins_non_traitees_total}), sans effet.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class GardeRedis {

    private static final Logger log = LoggerFactory.getLogger(GardeRedis.class);
    /** Taille maximale de la correspondance run -> production (les plus anciennes entrées sont oubliées au-delà). */
    private static final int BORNE = 200_000;

    private final MagasinExecutions magasin;
    private final LeaseService lease;
    private final ClockService clock;
    private final Counter finsNonTraitees;
    private final Map<Long, Long> productions = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Long> eldest) {
            return size() > BORNE;
        }
    });

    public GardeRedis(MagasinExecutions magasin, LeaseService lease, ClockService clock, MeterRegistry registry) {
        this.magasin = magasin;
        this.lease = lease;
        this.clock = clock;
        this.finsNonTraitees = Counter.builder("scheduler_moteur_fins_non_traitees_total")
                .description("Fins de runs du magasin reçues mais pas encore traitées (lot 5 du moteur Redis)")
                .register(registry);
    }

    /** Mémorise la production d'un run lancé par cette instance. */
    public void memoriser(long runId, long productionId) {
        productions.put(runId, productionId);
    }

    private Optional<EtatRun> lire(Long runId) {
        Long production = runId == null ? null : productions.get(runId);
        return production == null ? Optional.empty() : magasin.run(production, runId);
    }

    /** Tentative en cours si le run est RUNNING et lancé par cette instance, sinon {@code null} : rien ne doit être exécuté. */
    public Integer tentativeLancable(Long runId) {
        return lire(runId)
                .filter(r -> r.statut() == RunStatus.RUNNING && lease.instanceId().equals(r.instance()))
                .map(EtatRun::tentative).orElse(null);
    }

    /** RUNNING -> PENDING d'un run démarré mais jamais lancé (plus de place, pool arrêté) : remis dans sa file. */
    public boolean remettreEnAttenteSansLancement(Long runId) {
        Long production = runId == null ? null : productions.get(runId);
        return production != null && magasin.remettreEnFile(production, runId, lease.instanceId(), clock.now());
    }

    /** Fin d'un run reçue d'un exécuteur : lot 5. Journalisée et comptée, aucune écriture. */
    public void finNonTraitee(String operation, Long runId) {
        finsNonTraitees.increment();
        log.warn("Fin de run {} ({}) non traitée : le traitement des fins en mode redis est le lot 5", runId, operation);
    }
}
