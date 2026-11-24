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
    private final long cacheMs;
    private volatile Instantane instantane;

    /** Lecture d'ensemble du magasin : échantillons de durée par job et identifiants de toutes les productions. */
    private record Instantane(long expireNs, Map<Long, List<EchantillonDuree>> parJob, Set<Long> productions) {
    }

    public LecteurRedis(MagasinExecutions magasin, NomsDeConfiguration noms, ChainRepository chaines,
                        ChainStepRepository etapes, JobRepository jobs, AgentRepository agents,
                        com.homelab.app.scheduler.SchedulerProperties proprietes) {
        this.cacheMs = proprietes.getMoteur().getLectureCacheMs();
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
    public Optional<Comptes> comptes() {
        return Optional.of(new Comptes(magasin.enFile(), magasin.enCoursTotal(), magasin.productionsActives()));
    }

    @Override
    public List<ProductionVue> productions(Set<Long> restriction) {
        // ensemble vide = « toutes les productions » (c'est le sens voulu par les appelants : compteurs, planning, parallélisme)
        List<ProductionLue> lues = magasin.lireProductions(restriction);
        if (lues.isEmpty()) {
            return List.of();
        }
        Map<Long, NomsDeConfiguration.InfoChaine> infos = noms.chaines();
        List<ProductionVue> vues = new ArrayList<>(lues.size());
        // type courant du job (le SQL filtre sur job.type, pas sur le type figé dans le run)
        Set<Long> idsJobs = new java.util.HashSet<>();
        lues.forEach(l -> l.runs().forEach(r -> idsJobs.add(Long.parseLong(r.champs().get("job")))));
        Map<Long, String> types = idsJobs.isEmpty() ? Map.of() : noms.typesDesJobs(idsJobs);
        for (ProductionLue l : lues) {
            ProductionVue v = ProductionVue.de(l, infos.get(Long.parseLong(l.champs().get("chaine"))));
            vues.add(v.avecTypes(types));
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

    private Instantane instantane() {
        Instantane i = instantane;
        long maintenant = System.nanoTime();
        if (i != null && cacheMs > 0 && maintenant - i.expireNs() < 0) {
            return i;
        }
        Map<Long, List<EchantillonDuree>> parJob = new HashMap<>();
        Set<Long> ids = new java.util.HashSet<>();
        for (ProductionLue p : magasin.lireProductions(Set.of())) {
            ids.add(p.id());
            for (ProductionLue.RunLu lu : p.runs()) {
                RunVue r = RunVue.de(p.id(), lu);
                if (r.statut() == com.homelab.app.domain.RunStatus.DONE_OK && !r.force() && r.debut() != null && r.fin() != null
                        && r.fin().isAfter(r.debut())) {
                    parJob.computeIfAbsent(r.jobId(), k -> new ArrayList<>())
                            .add(new EchantillonDuree(r.id(), p.id(), r.debut(), r.fin()));
                }
            }
        }
        parJob.values().forEach(l -> l.sort(java.util.Comparator.comparing(EchantillonDuree::fin).reversed()
                .thenComparing(java.util.Comparator.comparingLong(EchantillonDuree::runId).reversed())));
        i = new Instantane(maintenant + cacheMs * 1_000_000L, parJob, Set.copyOf(ids));
        instantane = i;
        return i;
    }

    @Override
    public List<EchantillonDuree> echantillonsDuree(long jobId) {
        return instantane().parJob().getOrDefault(jobId, List.of());
    }

    @Override
    public Set<Long> idsDesProductions() {
        return instantane().productions();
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
