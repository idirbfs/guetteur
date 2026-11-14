package com.homelab.app.scheduler.run.executors;

import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.run.RunExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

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

    public AgentExecutor(ObjectProvider<RemiseDesRuns> remise) {
        this.remise = remise;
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
}
