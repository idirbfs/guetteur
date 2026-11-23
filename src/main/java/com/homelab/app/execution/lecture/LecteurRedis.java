package com.homelab.app.execution.lecture;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ProductionLue;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Mode {@code redis} : productions et runs lus dans le magasin, habillés par la configuration de postgres. */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class LecteurRedis implements LecteurExecutions {

    private final MagasinExecutions magasin;
    private final NomsDeConfiguration noms;
    private final ChainRepository chaines;
    private final ChainStepRepository etapes;
    private final JobRepository jobs;
    private final AgentRepository agents;

    public LecteurRedis(MagasinExecutions magasin, NomsDeConfiguration noms, ChainRepository chaines,
                        ChainStepRepository etapes, JobRepository jobs, AgentRepository agents) {
        this.magasin = magasin;
        this.noms = noms;
        this.chaines = chaines;
        this.etapes = etapes;
        this.jobs = jobs;
        this.agents = agents;
    }

    @Override
    public boolean actif() {
        return true;
    }

    @Override
    public List<ProductionVue> productions(Set<Long> restriction) {
        List<ProductionLue> lues = magasin.lireProductions(restriction);
        if (lues.isEmpty()) {
            return List.of();
        }
        Map<Long, NomsDeConfiguration.InfoChaine> infos = noms.chaines();
        List<ProductionVue> vues = new ArrayList<>(lues.size());
        for (ProductionLue l : lues) {
            vues.add(ProductionVue.de(l, infos.get(Long.parseLong(l.champs().get("chaine")))));
        }
        return vues;
    }

    @Override
    public Optional<ProductionVue> production(long productionId) {
        return magasin.lireProduction(productionId).map(l -> ProductionVue.de(l,
                noms.chaines().get(Long.parseLong(l.champs().get("chaine")))));
    }

    @Override
    public Production entite(ProductionVue v) {
        Production p = new Production();
        p.setId(v.id());
        p.setChain(chaines.findById(v.chaineId()).orElse(null));
        p.setDateProduction(v.date());
        p.setOccurrence(v.occurrence());
        p.setStatus(v.statut());
        p.setStartedAt(v.debut());
        p.setEndedAt(v.fin());
        p.setParentRunId(v.parentRunId());
        p.setEnErreur(v.enErreur());
        p.setMessageErreur(v.messageErreur());
        p.setScheduledAt(v.prevueLe());
        return p;
    }

    @Override
    public List<Run> entitesDesRuns(ProductionVue v) {
        Production p = entite(v);
        Map<Long, ChainStep> parEtape = etapes.findAllById(v.runs().stream().map(RunVue::etapeId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ChainStep::getId, e -> e));
        Map<Long, Job> parJob = jobs.findAllById(v.runs().stream().map(RunVue::jobId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(Job::getId, j -> j));
        Map<Long, Agent> parAgent = new HashMap<>();
        agents.findAllById(v.runs().stream().map(RunVue::agentId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet())).forEach(a -> parAgent.put(a.getId(), a));
        List<Run> res = new ArrayList<>(v.runs().size());
        for (RunVue r : v.runs().stream().sorted(java.util.Comparator.comparingLong(RunVue::id)).toList()) {
            Run run = new Run();
            run.setId(r.id());
            run.setProduction(p);
            run.setChainStep(parEtape.get(r.etapeId()));
            run.setJob(parJob.get(r.jobId()));
            run.setScheduledAt(r.programmeLe());
            run.setNextAttemptAt(r.prochainEssai());
            run.setStartedAt(r.debut());
            run.setEndedAt(r.fin());
            run.setStatus(r.statut());
            run.setAttempt(r.tentative());
            run.setExitCode(r.code());
            run.setOutputRef(r.sortie());
            run.setDetails(r.details());
            run.setForced(r.force());
            run.setSkippedByOperator(r.sauteParOperateur());
            run.setFinEnregistreeLe(r.finEnregistree());
            run.setRetardMs(r.retardMs());
            run.setInstanceId(r.instance());
            run.setLancementId(r.lancementId());
            run.setAgent(r.agentId() == null ? null : parAgent.get(r.agentId()));
            run.setRemisLe(r.remisLe());
            run.setRecuLe(r.recuLe());
            run.setMotifAttente(r.motif());
            res.add(run);
        }
        return res;
    }

    @Override
    public Map<Long, String> nomsDesJobs(Collection<Long> ids) {
        return ids.isEmpty() ? Map.of() : noms.jobs(ids);
    }

    @Override
    public Map<Long, String> nomsDesAgents(Collection<Long> ids) {
        return ids.isEmpty() ? Map.of() : noms.agents(ids);
    }
}
