package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinAgents.Lancement;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ResultatTransition;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs {@code AGENT} sur le magasin d'exécution (mode redis) : remise, accusés, résultats et comptes de la supervision. Les
 * tables d'agents restent dans postgres, seuls les runs vivent dans le magasin. Appelée par {@code RunStateService} (accusés,
 * résultats), {@code RemiseDesRuns}, {@code ResultatsAgent} et la supervision ; aucune écriture dans la table {@code run}.
 *
 * <p>Un résultat ({@code FINI}) ne s'applique qu'à un run {@code RUNNING} sous le MÊME {@code lancementId} et sur la tentative
 * lue : un résultat rejoué, périmé ou d'un run arrêté ne change rien (l'acquittement reste toujours envoyé par l'appelant).
 * Aucun jeton, variable de {@code LANCER} ni sortie brute n'entre dans le magasin.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class GardeAgentsRedis {

    private static final Logger log = LoggerFactory.getLogger(GardeAgentsRedis.class);

    private final MagasinExecutions magasin;

    /** Journal d'exploitation (#266) ; absent des montages de test qui n'en ont pas besoin. */
    private com.homelab.app.scheduler.JournalSysteme journal;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJournal(com.homelab.app.scheduler.JournalSysteme journal) {
        this.journal = journal;
    }
    private final MagasinAgents agents;
    private final ClockService clock;
    private final SourceConfiguration source;
    private final SchedulerMetrics metrics;

    public GardeAgentsRedis(MagasinExecutions magasin, MagasinAgents agents, ClockService clock, SourceConfiguration source,
                            SchedulerMetrics metrics) {
        this.magasin = magasin;
        this.agents = agents;
        this.clock = clock;
        this.source = source;
        this.metrics = metrics;
    }

    // ------------------------------------------------------------------ lecture

    public List<RefRun> pretsPourAgent(long agentId, int n) {
        return agents.pretsPourAgent(agentId, n);
    }

    public int enCours(long agentId) {
        return agents.enCoursDeLAgent(agentId);
    }

    public int enAttente(long agentId) {
        return agents.enAttenteDeLAgent(agentId);
    }

    public Optional<Lancement> lancement(long productionId, long runId) {
        return agents.lancement(productionId, runId);
    }

    public Optional<RefRun> runDuLancement(String lancementId) {
        return agents.runDuLancement(lancementId);
    }

    public List<RefRun> remisSansRecu(long agentId, Instant avant) {
        return agents.remisSansRecu(agentId, avant);
    }

    public Optional<EtatRun> run(RefRun ref) {
        return magasin.run(ref.productionId(), ref.runId());
    }

    /** Entité {@link Run} non persistée (jamais sauvegardée) d'un run du magasin, pour préparer le LANCER ou masquer la sortie. */
    public Optional<Run> construireRun(RefRun ref) {
        Optional<EtatProduction> p = magasin.production(ref.productionId());
        Optional<EtatRun> r = magasin.run(ref.productionId(), ref.runId());
        if (p.isEmpty() || r.isEmpty()) {
            return Optional.empty();
        }
        Run run = source.construireRun(p.get(), r.get());
        agents.lancement(ref.productionId(), ref.runId()).ifPresent(l -> run.setLancementId(l.lancementId()));
        return Optional.of(run);
    }

    // ------------------------------------------------------------------ remise et accusés

    /**
     * Remise atomique d'un lot, acquittée (WAIT) avant retour : seuls les runs renvoyés peuvent recevoir un LANCER. À appeler
     * sous le verrou de ligne de l'agent (suspension et {@code runs_max} relus par l'appelant).
     */
    public List<RefRun> remettreLot(long agentId, int runsMax, List<Remise> demandes) {
        Instant maintenant = clock.now();
        List<RefRun> pris = agents.remettreAgentLot(agentId, runsMax, demandes, maintenant);
        pris.forEach(r -> metrics.runDispatched());
        return pris;
    }

    /** Run en échec avant toute remise (payload illisible) : {@code PENDING -> DONE_KO}, puis la production est à réévaluer. */
    public boolean echecAvantRemise(long productionId, long runId, String details) {
        Instant maintenant = clock.now();
        ResultatTransition res = magasin.transition(productionId, runId, RunStatus.PENDING, RunStatus.DONE_KO,
                Map.of("fin", maintenant.toString(), "details", borner(details)));
        if (res != ResultatTransition.FAITE) {
            return false;
        }
        magasin.reinscrire(productionId, maintenant);
        log.info("Run {} (production {}) -> DONE_KO avant remise", runId, productionId);
        metrics.runTermine("AGENT", RunStatus.DONE_KO.name());
        return true;
    }

    public boolean marquerRecu(long agentId, String lancementId) {
        return agents.marquerRecu(agentId, lancementId, clock.now());
    }

    public boolean marquerRenvoi(String lancementId, Instant avant) {
        return agents.marquerRenvoi(lancementId, avant, clock.now());
    }

    public boolean demarrageAgent(String lancementId, Instant debut, String pid) {
        return agents.demarrageAgent(lancementId, debut, pid == null ? null : "pid:" + pid);
    }

    // ------------------------------------------------------------------ résultats

    /** Run RUNNING sous ce lancement (et son état), sinon vide : un résultat périmé n'a aucun effet. */
    private Optional<EtatRun> courant(String lancementId) {
        Optional<RefRun> ref = lancementId == null ? Optional.empty() : agents.runDuLancement(lancementId);
        if (ref.isEmpty()) {
            return Optional.empty();
        }
        Optional<EtatRun> run = magasin.run(ref.get().productionId(), ref.get().runId());
        Optional<Lancement> l = agents.lancement(ref.get().productionId(), ref.get().runId());
        return run.filter(r -> r.statut() == RunStatus.RUNNING && l.isPresent() && l.get().lancementId().equals(lancementId));
    }

    /** {@code DONE_OK} ou {@code DONE_KO} sous ce lancement, à l'heure de fin corrigée. Vrai si ce résultat a terminé le run. */
    public boolean terminerAgent(String lancementId, RunStatus statut, Integer code, String details, Instant finCorrigee) {
        Optional<EtatRun> run = courant(lancementId);
        if (run.isEmpty()) {
            return false;
        }
        EtatRun r = run.get();
        if (magasin.terminer(r.productionId(), r.id(), r.tentative(), statut, code, borner(details), finCorrigee)
                != ResultatTransition.FAITE) {
            return false;
        }
        log.info("Run {} (production {}) -> {} (résultat de l'agent)", r.id(), r.productionId(), statut);
        metrics.runTermine("AGENT", statut.name());
        return true;
    }

    /**
     * Échec remonté par l'agent : nouvel essai planifié tant que le job le permet ({@code tentative < 1 + retries}), sinon
     * {@code DONE_KO}. Un seul CAS sur la tentative lue dans les deux cas.
     */
    public boolean echecAgent(String lancementId, Integer code, String details, Instant finCorrigee) {
        Optional<EtatRun> run = courant(lancementId);
        if (run.isEmpty()) {
            return false;
        }
        EtatRun r = run.get();
        SourceConfiguration.Fin fin = source.fin(r.jobId());
        if (r.tentative() < 1 + fin.retries()) {
            Instant maintenant = clock.now();
            if (magasin.planifierRetry(r.productionId(), r.id(), r.tentative(), code, borner(details), finCorrigee,
                    maintenant.plusSeconds(fin.delaiSecondes())) != ResultatTransition.FAITE) {
                return false;
            }
            log.warn("Run {} en échec sur l'agent, tentative suivante dans {} s ({}/{})", r.id(), fin.delaiSecondes(),
                    r.tentative(), 1 + fin.retries());
            return true;
        }
        boolean fait = terminerAgent(lancementId, RunStatus.DONE_KO, code, details, finCorrigee);
        if (fait && journal != null && fin.retries() > 0) {
            magasin.production(r.productionId()).ifPresent(p -> journal.abandon(p.chaineId(), p.id(), r.id(), r.tentative()));
        }
        return fait;
    }

    /** Garde la fin de la sortie (c'est là que se trouve le message d'erreur) dans la limite du magasin. */
    private static String borner(String details) {
        if (details == null) {
            return "";
        }
        return details.length() <= EtatRun.DETAILS_MAX ? details : details.substring(details.length() - EtatRun.DETAILS_MAX);
    }
}
