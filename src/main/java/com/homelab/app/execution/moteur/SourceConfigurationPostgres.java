package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.scheduler.ErreurApplication;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.DependanceLegere;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Configuration lue dans postgres (chaînes, étapes, dépendances, jobs) : lectures seules. Les prérequis sont gardés en
 * cache par (chaîne, version) : une publication change la version, donc la conception est relue. Priorité et ressources
 * d'un job sont gardées {@link #VALIDITE_MS} (un job modifié est pris en compte au plus tard après ce délai).
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class SourceConfigurationPostgres implements SourceConfiguration {

    /** Durée de validité (ms) de la priorité et des ressources d'un job en cache. */
    static final long VALIDITE_MS = 30_000;
    /** Borne des caches : au-delà, ils sont vidés (relus à la demande). */
    private static final int BORNE = 100_000;

    private record Conception(int version, Map<Long, List<Prerequis>> parEtape) {
    }

    private record Entite<T>(T valeur, long lueLe) {
    }

    private record ConfigJob(int priorite, List<BesoinRessource> ressources, Fin fin, Integer timeout, long lueLe) {
    }

    private final ChainDependencyRepository dependances;
    private final ChainRepository chaines;
    private final ChainStepRepository etapes;
    private final JobRepository jobs;
    private final JobRessourceRepository ressources;
    private final RessourceRepository definitions;
    private final VariableService variables;
    private final ChainLinkRepository liens;
    private final ProductionRepository productions;
    private final long validiteConfigMs;
    private final int borneConfigs;
    private final Map<Long, Conception> conceptions = new ConcurrentHashMap<>();
    private final Map<Long, ConfigJob> configsJob = new ConcurrentHashMap<>();
    private final Map<Long, Contexte> contextes = new ConcurrentHashMap<>();
    private final Map<Long, Entite<Chain>> chainesLues = new ConcurrentHashMap<>();
    private final Map<Long, Entite<ChainStep>> etapesLues = new ConcurrentHashMap<>();
    private final Map<Long, Entite<Job>> jobsLus = new ConcurrentHashMap<>();

    public SourceConfigurationPostgres(ChainDependencyRepository dependances, ChainRepository chaines,
                                       ChainStepRepository etapes, JobRepository jobs, JobRessourceRepository ressources,
                                       RessourceRepository definitions, VariableService variables, ChainLinkRepository liens,
                                       ProductionRepository productions, com.homelab.app.scheduler.SchedulerProperties proprietes) {
        this.validiteConfigMs = proprietes.getMoteur().getConfigValiditeMs();
        this.borneConfigs = proprietes.getMoteur().getConfigBorne();
        this.liens = liens;
        this.productions = productions;
        this.dependances = dependances;
        this.chaines = chaines;
        this.etapes = etapes;
        this.jobs = jobs;
        this.ressources = ressources;
        this.definitions = definitions;
        this.variables = variables;
    }

    @Override
    public List<Prerequis> prerequis(long chaineId, int version, long etapeId) {
        Conception c = conceptions.get(chaineId);
        if (c == null || c.version() != version) {
            c = lireConception(chaineId, version);
            if (conceptions.size() > BORNE) {
                conceptions.clear();
            }
            conceptions.put(chaineId, c);
        }
        return c.parEtape().getOrDefault(etapeId, List.of());
    }

    private Conception lireConception(long chaineId, int version) {
        Map<Long, List<Prerequis>> parEtape = new HashMap<>();
        for (DependanceLegere d : dependances.dependancesLegeres(chaineId)) {
            if (d.prerequisRetire()) {
                continue; // un prérequis retiré n'a plus de run dans les productions créées après son retrait
            }
            parEtape.computeIfAbsent(d.etapeId(), k -> new ArrayList<>()).add(new Prerequis(d.prerequisId(), d.condition()));
        }
        return new Conception(version, parEtape);
    }

    private ConfigJob configJob(long jobId) {
        long maintenant = System.currentTimeMillis();
        ConfigJob c = configsJob.get(jobId);
        if (c == null || maintenant - c.lueLe() > validiteConfigMs) {
            Job job = jobs.findById(jobId).orElse(null);
            c = configDe(job, job == null ? List.of() : besoins(jobId), maintenant);
            if (configsJob.size() > borneConfigs) {
                configsJob.clear();
            }
            configsJob.put(jobId, c);
        }
        return c;
    }

    private static ConfigJob configDe(Job job, List<BesoinRessource> besoins, long maintenant) {
        Integer priorite = job == null ? null : job.getPriorite();
        Fin fin = job == null ? new Fin(0, 60, true) : new Fin(
                job.getRetryCount() == null ? 0 : job.getRetryCount(),
                job.getRetryDelaySeconds() == null ? 60 : job.getRetryDelaySeconds(),
                job.getPropagerErreur() == null || job.getPropagerErreur());
        return new ConfigJob(priorite == null ? 0 : priorite, besoins, fin, job == null ? null : job.getTimeoutSeconds(), maintenant);
    }

    @Override
    public void preparerLot(java.util.Collection<Long> idsChaines, java.util.Collection<Long> idsEtapes, java.util.Collection<Long> idsJobs) {
        long maintenant = System.currentTimeMillis();
        List<Long> chainesManquantes = idsChaines.stream().distinct()
                .filter(id -> perimee(chainesLues.get(id), maintenant)).toList();
        if (!chainesManquantes.isEmpty()) {
            if (chainesLues.size() > BORNE) {
                chainesLues.clear();
            }
            chaines.findAllById(chainesManquantes).forEach(c -> chainesLues.put(c.getId(), new Entite<>(c, maintenant)));
        }
        List<Long> etapesManquantes = idsEtapes.stream().distinct()
                .filter(id -> perimee(etapesLues.get(id), maintenant)).toList();
        if (!etapesManquantes.isEmpty()) {
            if (etapesLues.size() > BORNE) {
                etapesLues.clear();
            }
            etapes.findAllById(etapesManquantes).forEach(e -> etapesLues.put(e.getId(), new Entite<>(e, maintenant)));
        }
        chargerJobs(idsJobs.stream().distinct().filter(id -> perimee(jobsLus.get(id), maintenant)).toList(), maintenant);
    }

    @Override
    public void preparerConfigs(java.util.Collection<Long> idsJobs) {
        long maintenant = System.currentTimeMillis();
        chargerJobs(idsJobs.stream().distinct().filter(id -> {
            ConfigJob c = configsJob.get(id);
            return c == null || maintenant - c.lueLe() > validiteConfigMs;
        }).toList(), maintenant);
    }

    /** Jobs, ressources et définitions de ressources de ces jobs : trois requêtes groupées ; remplit les caches de jobs et de configurations. */
    private void chargerJobs(List<Long> jobsManquants, long maintenant) {
        if (jobsManquants.isEmpty()) {
            return;
        }
        if (jobsLus.size() > BORNE) {
            jobsLus.clear();
        }
        if (configsJob.size() > borneConfigs) {
            configsJob.clear();
        }
        // ressources de tous les jobs du lot en une requête, définitions des ressources en une autre
        Map<Long, List<JobRessource>> liensParJob = new HashMap<>();
        for (JobRessource l : ressources.findByJobIdInOrderByJobIdAscRessourceIdAsc(jobsManquants)) {
            liensParJob.computeIfAbsent(l.getJobId(), k -> new ArrayList<>()).add(l);
        }
        Map<Long, Ressource> definitionsParId = new HashMap<>();
        if (!liensParJob.isEmpty()) {
            definitions.findAllById(liensParJob.values().stream().flatMap(List::stream).map(JobRessource::getRessourceId)
                    .distinct().toList()).forEach(r -> definitionsParId.put(r.getId(), r));
        }
        for (Job job : jobs.findAllById(jobsManquants)) {
            List<BesoinRessource> besoins = new ArrayList<>();
            for (JobRessource l : liensParJob.getOrDefault(job.getId(), List.of())) {
                Ressource r = definitionsParId.get(l.getRessourceId());
                if (r != null) {
                    besoins.add(new BesoinRessource(r.getId(), r.getName(), l.getQuantite(), r.getCapacite(), r.getTtlSecondes()));
                }
            }
            jobsLus.put(job.getId(), new Entite<>(job, maintenant));
            configsJob.put(job.getId(), configDe(job, besoins, maintenant));
        }
    }

    private static boolean perimee(Entite<?> e, long maintenant) {
        return e == null || maintenant - e.lueLe() > VALIDITE_MS;
    }

    @Override
    public int priorite(long jobId) {
        return configJob(jobId).priorite();
    }

    @Override
    public List<BesoinRessource> ressources(long jobId) {
        return configJob(jobId).ressources();
    }

    /** Besoins du job (par ressource croissante) avec capacité et TTL de chaque ressource. */
    private List<BesoinRessource> besoins(long jobId) {
        List<JobRessource> liens = ressources.findByJobIdOrderByRessourceId(jobId);
        if (liens.isEmpty()) {
            return List.of();
        }
        Map<Long, Ressource> parId = new HashMap<>();
        definitions.findAllById(liens.stream().map(JobRessource::getRessourceId).toList()).forEach(r -> parId.put(r.getId(), r));
        List<BesoinRessource> res = new ArrayList<>();
        for (JobRessource l : liens) {
            Ressource r = parId.get(l.getRessourceId());
            if (r != null) {
                res.add(new BesoinRessource(r.getId(), r.getName(), l.getQuantite(), r.getCapacite(), r.getTtlSecondes()));
            }
        }
        return res;
    }

    @Override
    public Contexte contexte(long chaineId) {
        Contexte c = contextes.get(chaineId);
        if (c == null) {
            Chain chain = chaines.findById(chaineId).orElse(null);
            c = new Contexte(chain == null || chain.getEnvironmentCode() == null ? "inconnue" : chain.getEnvironmentCode(),
                    chain == null ? "inconnue" : chain.getName());
            if (chain != null) {
                if (contextes.size() > BORNE) {
                    contextes.clear();
                }
                contextes.put(chaineId, c);
            }
        }
        return c;
    }

    @Override
    public Fin fin(long jobId) {
        return configJob(jobId).fin();
    }

    @Override
    public Integer timeoutSecondes(long jobId) {
        return configJob(jobId).timeout();
    }

    @Override
    public String payload(long jobId) {
        return jobs.findById(jobId).map(Job::getTaskPayload).orElse(null);
    }

    @Override
    public String messageErreur(EtatProduction production, EtatRun etat) {
        Run run = construire(production, etat, false);
        String brut = ErreurApplication.lireMessage(run.getJob().getTaskPayload());
        String rendu = new TemplateRenderer().renderTexte(brut, variables.resolve(run));
        for (String secret : variables.secretValues(run)) {
            rendu = rendu.replace(secret, "***");
        }
        return ErreurApplication.borner(rendu);
    }

    @Override
    public Run construireRun(EtatProduction production, EtatRun etat) {
        return construire(production, etat, true);
    }

    private Run construire(EtatProduction production, EtatRun etat, boolean avecEtape) {
        long maintenant = System.currentTimeMillis();
        Entite<Chain> ec = chainesLues.get(production.chaineId());
        Chain chain = ec != null && !perimee(ec, maintenant) ? ec.valeur() : chaines.findById(production.chaineId()).orElseThrow(
                () -> new IllegalStateException("Chaîne " + production.chaineId() + " introuvable"));
        Entite<ChainStep> ee = avecEtape ? etapesLues.get(etat.etapeId()) : null;
        ChainStep etape = !avecEtape ? null : ee != null && !perimee(ee, maintenant) ? ee.valeur()
                : etapes.findById(etat.etapeId()).orElseThrow(() -> new IllegalStateException("Étape " + etat.etapeId() + " introuvable"));
        Entite<Job> ej = jobsLus.get(etat.jobId());
        Job job = ej != null && !perimee(ej, maintenant) ? ej.valeur() : jobs.findById(etat.jobId()).orElseThrow(
                () -> new IllegalStateException("Job " + etat.jobId() + " introuvable"));
        Production p = new Production();
        p.setId(production.id());
        p.setChain(chain);
        p.setDateProduction(production.date());
        p.setOccurrence(production.occurrence());
        Run run = new Run();
        run.setId(etat.id());
        run.setProduction(p);
        run.setChainStep(etape);
        run.setJob(job);
        run.setStatus(etat.statut());
        run.setAttempt(Math.max(0, etat.tentative() - 1));
        run.setSkippedByOperator(etat.sauteParOperateur());
        return run;
    }

    @Override
    public List<LienEntrant> liensEntrants(long chaineId) {
        if (liens == null) {
            return List.of();
        }
        return liens.findByToChainIdIn(List.of(chaineId)).stream()
                .map(l -> new LienEntrant(l.getFromChainId(), l.getCondition())).toList();
    }

    @Override
    public java.util.Optional<com.homelab.app.domain.ProductionStatus> statutArchive(long chaineId, java.time.LocalDate date,
                                                                                    int occurrence) {
        if (productions == null) {
            return java.util.Optional.empty();
        }
        java.util.TreeMap<Integer, com.homelab.app.domain.ProductionStatus> parOccurrence = new java.util.TreeMap<>();
        for (Object[] l : productions.etatsDesSources(List.of(chaineId), List.of(date))) {
            parOccurrence.put(((Number) l[2]).intValue(), (com.homelab.app.domain.ProductionStatus) l[3]);
        }
        return java.util.Optional.ofNullable(parOccurrence.floorEntry(occurrence)).map(java.util.Map.Entry::getValue);
    }

    @Override
    public Long agentDuJob(long jobId) {
        return jobs.findById(jobId).map(Job::getAgentId).orElse(null);
    }
}
