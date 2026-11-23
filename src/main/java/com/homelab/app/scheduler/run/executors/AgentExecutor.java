package com.homelab.app.scheduler.run.executors;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.AgentOrdreEnAttente;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentOrdreEnAttenteRepository;
import com.homelab.app.scheduler.run.RunExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Jobs {@code AGENT} : script exécuté par un agent distant (spec §5.1, §7). Le moteur ne parle jamais à un agent :
 * {@link #dispatch} signale seulement à {@link RemiseDesRuns} qu'un run de l'agent du job est prêt, sans bloquer ni
 * interroger la base. La remise (CAS {@code PENDING → RUNNING} puis {@code LANCER}) est faite par la réplique qui tient
 * la session de l'agent ; la fin arrive par le {@code FINI} de l'agent, jamais par poll ni par délai côté serveur.
 *
 * <p>Avec {@code scheduler.agents.enabled=false} (pas de {@link RemiseDesRuns}), les runs {@code AGENT} restent
 * {@code PENDING} : ils ne sont ni lancés ni mis en échec.
 */
@Component
public class AgentExecutor implements RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentExecutor.class);

    private final ObjectProvider<RemiseDesRuns> remise;
    private final ObjectProvider<AgentRegistry> registre;
    private final AgentOrdreEnAttenteRepository ordres;
    private final TransactionTemplate transactionPropre;
    /** Runs AGENT du magasin (mode redis seulement) : un run construit par le moteur ne porte pas son lancement. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;

    public AgentExecutor(ObjectProvider<RemiseDesRuns> remise, ObjectProvider<AgentRegistry> registre,
                         AgentOrdreEnAttenteRepository ordres, PlatformTransactionManager transactions) {
        this.remise = remise;
        this.registre = registre;
        this.ordres = ordres;
        this.transactionPropre = new TransactionTemplate(transactions);
        this.transactionPropre.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public JobType type() {
        return JobType.AGENT;
    }

    @Override
    public boolean remiseExterne() {
        return true;
    }

    @Override
    public boolean sondeParPoll() {
        return false;
    }

    /** Réveil de la remise pour l'agent du job (identifiant lu sans charger l'agent). Le run reste {@code PENDING}. */
    @Override
    public void dispatch(Run run) {
        Long agentId = run.getJob().getAgentId();
        if (agentId == null) {
            log.warn("Run {} : job AGENT « {} » sans agent, rien à remettre", run.getId(), run.getJob().getName());
            return;
        }
        RemiseDesRuns r = remise.getIfAvailable();
        if (r != null) {
            r.signaler(agentId);
        }
    }

    /**
     * Arrêt d'un run {@code RUNNING} remis à un agent (spec §7.3). N'envoie rien lui-même : le run passe {@code ABORTED}
     * par le chemin opérateur (CAS), et l'{@code ARRETER} part APRÈS le commit de cette transaction, jamais dans la
     * transaction (aucun envoi WebSocket sous verrou). Agent connecté ici : {@code ARRETER} envoyé ; sinon (hors ligne,
     * connecté à une autre réplique, envoi impossible) : ordre inséré dans {@code agent_ordre_en_attente}, dans une
     * transaction propre, et rejoué par la réplique qui tient la session.
     *
     * @return vrai si un lancement est en cours chez l'agent (l'arrêt lui est transmis, tôt ou tard) ; faux pour un run
     *         non remis (rien à arrêter côté agent)
     */
    @Override
    public boolean abort(Run run) {
        Long agentId = run.getAgentId();
        String lancementId = run.getLancementId();
        if (redis != null && (agentId == null || lancementId == null)) {
            var l = redis.lancement(run.getProduction().getId(), run.getId());
            if (l.isPresent()) {
                agentId = l.get().agentId();
                lancementId = l.get().lancementId();
            }
        }
        if (run.getStatus() != RunStatus.RUNNING || agentId == null || lancementId == null) {
            return false;
        }
        Long agent = agentId;
        String lancement = lancementId;
        Runnable envoi = () -> transmettreArret(agent, lancement, run.getId());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    envoi.run();
                }
            });
        } else {
            envoi.run();
        }
        return true;
    }

    private void transmettreArret(Long agentId, String lancementId, Long runId) {
        try {
            AgentRegistry r = registre.getIfAvailable();
            if (r != null && r.estConnecteIci(agentId) && r.envoyer(agentId, new MessageAgent.Arreter(lancementId))) {
                log.info("Run {} : ARRETER du lancement {} envoyé à l'agent {}", runId, lancementId, agentId);
                return;
            }
            transactionPropre.executeWithoutResult(
                    st -> ordres.save(new AgentOrdreEnAttente(agentId, "ARRETER", lancementId)));
            log.info("Run {} : agent {} injoignable ici, ARRETER du lancement {} mis en file", runId, agentId,
                    lancementId);
        } catch (RuntimeException e) {
            // le run est déjà ABORTED : on ne fait pas échouer l'action de l'opérateur
            log.error("Run {} : arrêt du lancement {} sur l'agent {} non transmis ({})", runId, lancementId, agentId,
                    e.getClass().getSimpleName());
        }
    }
}
