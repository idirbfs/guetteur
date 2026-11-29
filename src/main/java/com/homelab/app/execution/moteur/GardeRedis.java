package com.homelab.app.execution.moteur;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ResultatTransition;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.run.RunStateService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Garde de lancement et fins des runs du magasin (mode redis), appelée par {@code RunStateService} à la place de ses accès
 * postgres : rien n'est écrit dans la table {@code run}. La production d'un run {@code RUNNING} se retrouve dans le magasin
 * (correspondance run -> production tenue par les scripts), pas en mémoire : n'importe quelle réplique peut conclure un run.
 *
 * <p>Fins : succès et échecs passent par {@link MagasinExecutions#terminer} avec un CAS sur la tentative (le résultat d'une
 * tentative périmée, d'un run arrêté ou déjà conclu est ignoré). Un échec avec des essais restants est planifié
 * ({@link MagasinExecutions#planifierRetry}), comme {@code RunStateService.echouer} en mode postgres. Une fin pour un run
 * inconnu du magasin est comptée ({@code scheduler_moteur_fins_non_traitees_total}) et journalisée.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class GardeRedis {

    private static final Logger log = LoggerFactory.getLogger(GardeRedis.class);

    private final MagasinExecutions magasin;

    /** Journal d'exploitation (#266) ; absent des montages de test qui n'en ont pas besoin. */
    private com.homelab.app.scheduler.JournalSysteme journal;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJournal(com.homelab.app.scheduler.JournalSysteme journal) {
        this.journal = journal;
    }
    private final LeaseService lease;
    private final ClockService clock;
    private final SourceConfiguration source;
    private final SchedulerMetrics metrics;
    private final Counter finsNonTraitees;

    public GardeRedis(MagasinExecutions magasin, LeaseService lease, ClockService clock, MeterRegistry registry,
                      SourceConfiguration source, SchedulerMetrics metrics) {
        this.magasin = magasin;
        this.lease = lease;
        this.clock = clock;
        this.source = source;
        this.metrics = metrics;
        this.finsNonTraitees = Counter.builder("scheduler_moteur_fins_non_traitees_total")
                .description("Fins de runs reçues pour un run inconnu du magasin (déjà conclu, retiré ou jamais démarré ici)")
                .register(registry);
    }

    /** Run RUNNING (production retrouvée dans le magasin) ; vide si le run n'est pas en cours d'exécution. */
    private Optional<EtatRun> lire(Long runId) {
        if (runId == null) {
            return Optional.empty();
        }
        OptionalLong production = magasin.productionDuRun(runId);
        return production.isEmpty() ? Optional.empty() : magasin.run(production.getAsLong(), runId);
    }

    /** Tentative en cours si le run est RUNNING et lancé par cette instance, sinon {@code null} : rien ne doit être exécuté. */
    public Integer tentativeLancable(Long runId) {
        return lire(runId)
                .filter(r -> r.statut() == RunStatus.RUNNING && lease.instanceId().equals(r.instance()))
                .map(EtatRun::tentative).orElse(null);
    }

    /** RUNNING -> PENDING d'un run démarré mais jamais lancé (plus de place, pool arrêté) : remis dans sa file. */
    public boolean remettreEnAttenteSansLancement(Long runId) {
        OptionalLong production = runId == null ? OptionalLong.empty() : magasin.productionDuRun(runId);
        return production.isPresent()
                && magasin.remettreEnFile(production.getAsLong(), runId, lease.instanceId(), clock.now());
    }

    /**
     * Conclut un run RUNNING (succès ou échec définitif). {@code tentative} non nulle : seule cette tentative est conclue.
     *
     * @return vrai si cette fin a conclu le run
     */
    public boolean terminer(Long runId, Integer tentative, RunStatus statut, Integer code, String details) {
        if (statut != RunStatus.DONE_OK && statut != RunStatus.DONE_KO) {
            log.warn("Run {} : statut de fin {} non géré en mode redis", runId, statut);
            return false;
        }
        Optional<EtatRun> run = lire(runId);
        if (run.isEmpty()) {
            finInconnue("terminer", runId);
            return false;
        }
        ResultatTransition res = magasin.terminer(run.get().productionId(), runId, tentative, statut, code, borner(details),
                clock.now());
        if (res != ResultatTransition.FAITE) {
            log.info("Run {} : fin {} ignorée (le run n'est plus RUNNING sur cette tentative)", runId, statut);
            return false;
        }
        log.info("Run {} (production {}) -> {}", runId, run.get().productionId(), statut);
        metrics.runTermine(run.get().type().name(), statut.name());
        return true;
    }

    /**
     * Échec d'un run RUNNING : nouvel essai planifié si le job en permet encore un ({@code tentative < 1 + retries}, délai
     * {@code retryDelaySeconds}), sinon {@code DONE_KO}. Une tentative périmée est ignorée.
     */
    public boolean echouer(Long runId, Integer tentative, Integer code, String details) {
        Optional<EtatRun> lu = lire(runId);
        if (lu.isEmpty()) {
            finInconnue("echouer", runId);
            return false;
        }
        EtatRun run = lu.get();
        if (run.statut() != RunStatus.RUNNING || (tentative != null && run.tentative() != tentative)) {
            log.info("Run {} : échec de la tentative {} ignoré (run {}, tentative courante {})", runId, tentative, run.statut(),
                    run.tentative());
            return false;
        }
        SourceConfiguration.Fin fin = source.fin(run.jobId());
        if (run.tentative() < 1 + fin.retries()) {
            Instant maintenant = clock.now();
            ResultatTransition res = magasin.planifierRetry(run.productionId(), runId, run.tentative(), code, borner(details),
                    maintenant, maintenant.plusSeconds(fin.delaiSecondes()));
            if (res == ResultatTransition.FAITE) {
                log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})", runId, fin.delaiSecondes(), run.tentative(),
                        1 + fin.retries());
                return true;
            }
            return false;
        }
        boolean fait = terminer(runId, run.tentative(), RunStatus.DONE_KO, code, details);
        if (fait && journal != null && fin.retries() > 0) {
            magasin.production(run.productionId()).ifPresent(p -> journal.abandon(p.chaineId(), p.id(), runId, run.tentative()));
        }
        return fait;
    }

    /** Fins par lot (succès) ; renvoie les runs effectivement conclus. */
    public Set<Long> terminerLot(List<RunStateService.FinDeRun> fins) {
        Set<Long> conclus = new LinkedHashSet<>();
        for (RunStateService.FinDeRun f : fins) {
            Long id = f.run() == null ? null : f.run().getId();
            if (terminerSansLecture(id, f.tentative(), f.exitCode(), f.details(), typeDe(f))) {
                conclus.add(id);
            }
        }
        return conclus;
    }

    private static String typeDe(RunStateService.FinDeRun f) {
        try {
            return f.run().getJob() == null ? null : f.run().getJob().getType().name();
        } catch (RuntimeException e) {
            return null; // association non chargée : le type ne sert qu'à la métrique
        }
    }

    /**
     * Fin en succès d'un run dont l'appelant connaît déjà le type : seule la production est retrouvée (un HGET), le script
     * {@code terminer} vérifie lui-même que le run est RUNNING sur cette tentative. Évite de relire toute la ligne du run
     * (deux lectures par fin, dont le timer avait déjà fait la même).
     */
    private boolean terminerSansLecture(Long runId, Integer tentative, Integer code, String details, String type) {
        if (type == null) {
            return terminer(runId, tentative, RunStatus.DONE_OK, code, details);
        }
        OptionalLong production = runId == null ? OptionalLong.empty() : magasin.productionDuRun(runId);
        if (production.isEmpty()) {
            finInconnue("terminer", runId);
            return false;
        }
        ResultatTransition res = magasin.terminer(production.getAsLong(), runId, tentative, RunStatus.DONE_OK, code,
                borner(details), clock.now());
        if (res != ResultatTransition.FAITE) {
            log.info("Run {} : fin {} ignorée (le run n'est plus RUNNING sur cette tentative)", runId, RunStatus.DONE_OK);
            return false;
        }
        log.info("Run {} (production {}) -> {}", runId, production.getAsLong(), RunStatus.DONE_OK);
        metrics.runTermine(type, RunStatus.DONE_OK.name());
        return true;
    }

    /** Référence de sortie d'un run encore RUNNING (ex. Job K8S créé) ; faux si le run n'est plus RUNNING. */
    public boolean referencer(Long runId, String sortie) {
        OptionalLong production = runId == null ? OptionalLong.empty() : magasin.productionDuRun(runId);
        return production.isPresent() && magasin.referencerSiRunning(production.getAsLong(), runId, sortie);
    }

    private void finInconnue(String operation, Long runId) {
        finsNonTraitees.increment();
        log.warn("Fin de run {} ({}) : run inconnu du magasin (déjà conclu, retiré ou lancé par aucune réplique)", runId, operation);
    }

    private static String borner(String details) {
        return details == null || details.length() <= EtatRun.DETAILS_MAX ? details : details.substring(0, EtatRun.DETAILS_MAX);
    }
}
