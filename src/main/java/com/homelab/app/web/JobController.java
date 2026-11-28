package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.agent.ValidationJobAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.scheduler.ErreurApplication;
import com.homelab.app.scheduler.PorteLogique;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ExpectedDurationService;
import com.homelab.app.scheduler.SousChaineService;
import java.util.stream.Collectors;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Objects;

@Tag(name = "Jobs", description = "Catalogue des jobs")
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    /** Ressource consommée par un job : {@code quantite} jetons (absente : 1). */
    public record RessourceJob(Long ressourceId, Integer quantite) {
    }

    /** Priorités admises : de {@value #PRIORITE_MIN} à {@value #PRIORITE_MAX}. */
    public static final int PRIORITE_MIN = -1000;
    public static final int PRIORITE_MAX = 1000;

    /**
     * {@code priorite} : plus grand = lancé d'abord (absente : inchangée, 0 à la création). {@code ressources} : état
     * voulu complet des ressources consommées (absent : inchangé ; liste vide : aucune).
     */
    public record JobRequest(@NotBlank String name, String description,
                             @NotNull JobType type, String taskPayload,
                             @Min(1) Integer timeoutSeconds, @Min(0) Integer retryCount,
                             @Min(0) Integer retryDelaySeconds, Boolean enabled, Long agentId,
                             Boolean propagerErreur,
                             @Min(PRIORITE_MIN) @jakarta.validation.constraints.Max(PRIORITE_MAX) Integer priorite,
                             List<RessourceJob> ressources, String sorties, Long chainId) {

        /**
         * Constructeur sans {@code chainId} (lu à la création seulement : application propriétaire du job, obligatoire
         * sur {@code POST /jobs} ; un corps de conception l'ignore, la chaîne publiée fait foi).
         */
        public JobRequest(String name, String description, JobType type, String taskPayload,
                          Integer timeoutSeconds, Integer retryCount, Integer retryDelaySeconds, Boolean enabled, Long agentId,
                          Boolean propagerErreur, Integer priorite, List<RessourceJob> ressources, String sorties) {
            this(name, description, type, taskPayload, timeoutSeconds, retryCount, retryDelaySeconds,
                    enabled, agentId, propagerErreur, priorite, ressources, sorties, null);
        }

        /** Constructeur sans priorité, ressources ni sorties (absentes : inchangées). */
        public JobRequest(String name, String description, JobType type, String taskPayload,
                          Integer timeoutSeconds, Integer retryCount, Integer retryDelaySeconds, Boolean enabled, Long agentId,
                          Boolean propagerErreur) {
            this(name, description, type, taskPayload, timeoutSeconds, retryCount, retryDelaySeconds,
                    enabled, agentId, propagerErreur, null, null, null, null);
        }

        /** Constructeur sans {@code propagerErreur} ni {@code sorties} (absents : inchangés, vrai et aucune à la création). */
        public JobRequest(String name, String description, JobType type, String taskPayload,
                          Integer timeoutSeconds, Integer retryCount, Integer retryDelaySeconds, Boolean enabled, Long agentId) {
            this(name, description, type, taskPayload, timeoutSeconds, retryCount, retryDelaySeconds,
                    enabled, agentId, null, null, null, null, null);
        }

        /**
         * Recopie les champs sur le job (la chaîne propriétaire n'est pas touchée). Les compteurs et {@code enabled}
         * absents gardent la valeur du job ; description, payload et agent absents sont effacés. {@code agent} est
         * l'entité désignée par {@link #agentId()} (nulle si {@code agentId} est nul) : le record ne sait pas la
         * résoudre, l'appelant la fournit après avoir validé l'agent ({@code ValidationJobAgent}).
         */
        public void appliquerA(Job job, Agent agent) {
            job.setName(name);
            job.setDescription(description);
            job.setType(type);
            job.setTaskPayload(taskPayload);
            job.setAgent(agent);
            if (timeoutSeconds != null) {
                job.setTimeoutSeconds(timeoutSeconds);
            }
            if (retryCount != null) {
                job.setRetryCount(retryCount);
            }
            if (retryDelaySeconds != null) {
                job.setRetryDelaySeconds(retryDelaySeconds);
            }
            if (enabled != null) {
                job.setEnabled(enabled);
            }
            if (propagerErreur != null) {
                job.setPropagerErreur(propagerErreur);
            }
            if (priorite != null) {
                job.setPriorite(priorite);
            }
            if (sorties != null) { // vide : déclaration effacée
                job.setSorties(sorties.isBlank() ? null : sorties.strip());
            }
        }

        /** Vrai si {@link #appliquerA} changerait réellement le job (hors chaîne propriétaire). */
        public boolean differeDe(Job job) {
            return !Objects.equals(name, job.getName())
                    || !Objects.equals(description, job.getDescription())
                    || type != job.getType()
                    || !Objects.equals(taskPayload, job.getTaskPayload())
                    || (timeoutSeconds != null && !timeoutSeconds.equals(job.getTimeoutSeconds()))
                    || (retryCount != null && !retryCount.equals(job.getRetryCount()))
                    || (retryDelaySeconds != null && !retryDelaySeconds.equals(job.getRetryDelaySeconds()))
                    || (enabled != null && !enabled.equals(job.getEnabled()))
                    || (propagerErreur != null && !propagerErreur.equals(job.getPropagerErreur()))
                    || (priorite != null && !priorite.equals(job.getPriorite()))
                    || (sorties != null && !Objects.equals(sorties.isBlank() ? null : sorties.strip(), job.getSorties()))
                    || !Objects.equals(agentId, job.getAgentId());
        }
    }

    private final JobRepository jobRepository;
    private final AppAuth auth;
    private final ExpectedDurationService expectedDuration;
    private final AuditService audit;
    private final ChainStepRepository stepRepository;
    private final SousChaineService sousChaines;
    private final AgentRepository agentRepository;
    private final ValidationJobAgent validationAgent;
    private final PublicateurTempsReel temps;
    private final com.homelab.app.scheduler.LiensRessourcesJob liensRessources;
    private final com.homelab.app.repository.ChainRepository chainRepository;
    private final com.homelab.app.scheduler.SchedulerProperties properties;

    public JobController(JobRepository jobRepository, AppAuth auth,
                         ExpectedDurationService expectedDuration, AuditService audit,
                         ChainStepRepository stepRepository, SousChaineService sousChaines,
                         AgentRepository agentRepository, ValidationJobAgent validationAgent,
                         PublicateurTempsReel temps,
                         com.homelab.app.scheduler.LiensRessourcesJob liensRessources,
                         com.homelab.app.repository.ChainRepository chainRepository,
                         com.homelab.app.scheduler.SchedulerProperties properties) {
        this.properties = properties;
        this.liensRessources = liensRessources;
        this.chainRepository = chainRepository;
        this.temps = temps;
        this.agentRepository = agentRepository;
        this.validationAgent = validationAgent;
        this.sousChaines = sousChaines;
        this.stepRepository = stepRepository;
        this.audit = audit;
        this.expectedDuration = expectedDuration;
        this.jobRepository = jobRepository;
        this.auth = auth;
    }

    /**
     * Avec {@code ids} (liste séparée par des virgules) : tableau des jobs désignés. Sans paramètre {@code page} : ancien format (tableau JSON). Avec {@code page} : enveloppe paginée
     * {items,page,size,total}, triée par nom, filtrable par {@code q} (fragment du nom ou de la description). Le filtre ACL
     * est appliqué aux items de la page (avec la sécurité activée, une page peut contenir moins de {@code size} éléments).
     */
    @GetMapping
    public Object list(@RequestParam(required = false) Long chainId,
                       @RequestParam(required = false) Long environmentId,
                       @RequestParam(required = false) Integer page,
                       @RequestParam(required = false) Integer size,
                       @RequestParam(required = false) String q,
                       @RequestParam(required = false) List<Long> ids) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.JOB, ActionDroit.READ);
        if (ids != null) {
            // jobs désignés par leur id (ceux des étapes d'une chaîne) : pas de lecture du catalogue entier
            return jobRepository.findAllById(ids).stream()
                    .filter(j -> lisibles.permet(j))
                    .sorted(java.util.Comparator.comparing(Job::getName, String.CASE_INSENSITIVE_ORDER))
                    .collect(Collectors.toList());
        }
        if (page != null) {
            String motif = "%" + (q == null ? "" : q.trim().toLowerCase()) + "%";
            Page<Job> result = jobRepository.rechercher(chainId, environmentId, motif,
                    PageResponse.pageable(page, size, Sort.by(Sort.Order.asc("name").ignoreCase(), Sort.Order.asc("id"))));
            List<Job> visibles = result.getContent().stream()
                    .filter(j -> lisibles.permet(j))
                    .collect(Collectors.toList());
            return new PageResponse<>(visibles, result.getNumber(), result.getSize(), result.getTotalElements());
        }
        return listeComplete(chainId, environmentId, lisibles);
    }

    private List<Job> listeComplete(Long chainId, Long environmentId, AppAuth.Acces lisibles) {
        List<Job> jobs;
        if (chainId != null) {
            if (!chainRepository.existsById(chainId)) {
                throw new ResourceNotFoundException("Application introuvable : " + chainId);
            }
            jobs = jobRepository.findByChainIdOrderByName(chainId);
        } else if (environmentId != null) {
            jobs = jobRepository.findDeLEnvironnement(environmentId);
        } else {
            jobs = jobRepository.findAll();
        }
        // les portes logiques et les jobs « erreur d'application » font partie des chaînes, pas du catalogue de jobs
        return jobs.stream()
                .filter(j -> j.getType() != JobType.GATE && j.getType() != JobType.ERREUR_APPLICATION)
                .filter(lisibles::permet)
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public Job get(@PathVariable Long id) {
        Job job = find(id);
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.READ);
        return job;
    }

    /** Durée prévue (moyenne des 10 derniers DONE_OK, null sous 3 échantillons) et nombre d'échantillons utilisés. */
    public record JobStats(Long expectedSeconds, int samples) {
    }

    @GetMapping("/{id}/stats")
    public JobStats stats(@PathVariable Long id) {
        Job job = find(id);
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.READ);
        ExpectedDurationService.Stats s = expectedDuration.stats(id);
        return new JobStats(s.expectedSeconds().orElse(null), s.samples());
    }

    /** Nombre de chaînes distinctes ayant une étape non retirée sur ce job (« utilisé par N chaînes »). */
    public record JobUsage(int chains) {
    }

    @GetMapping("/{id}/usage")
    public JobUsage usage(@PathVariable Long id) {
        Job job = find(id);
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.READ);
        return new JobUsage(stepRepository.findChainIdsUsingJob(id).size());
    }

    @PostMapping
    @Transactional
    public Job create(@Valid @RequestBody JobRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        if (req.chainId() == null) {
            throw new RequeteInvalide("chainId est obligatoire : un job se crée dans une application");
        }
        // un job se juge sur sa chaîne propriétaire (droit d'environnement ou d'application)
        Chain proprietaire = chainRepository.findById(req.chainId())
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + req.chainId()));
        Job job = new Job();
        job.setChainId(proprietaire.getId());
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.WRITE);
        // job qui exécute du code (SHELL, SSH, SQL_SCRIPT, AGENT, K8S_JOB) : droit dédié en plus de JOB:WRITE
        if (req.type().executeDuCode()) {
            auth.assertDroit(job, TypeDroit.JOB, ActionDroit.EXECUTE_CODE);
        }
        if (jobRepository.existsByChainIdAndNameIgnoreCase(proprietaire.getId(), req.name())) {
            throw new ConflictException("Un job « " + req.name() + " » existe déjà dans cette application");
        }
        // job SUB_CHAIN : payload, cible et droits contrôlés avant toute écriture (400 sinon)
        sousChaines.verifierJob(null, new SousChaineService.VueJob(req.type(), req.taskPayload(), proprietaire.getEnvironment()));
        verifierAgent(req);
        verifierPorte(req);
        verifierErreurApplication(req);
        verifierSimule(req);
        verifierRessources(req, proprietaire);
        verifierSorties(req);
        apply(job, req);
        Job saved = jobRepository.save(job);
        liensRessources.remplacer(saved, req.ressources());
        audit.record("CREATE_JOB", cible(saved.getId()), OperatorIdentity.resolve(who),
                "job « " + saved.getName() + " » créé (id " + saved.getId() + ", type " + saved.getType() + ")");
        return saved;
    }

    @PutMapping("/{id}")
    @Transactional
    public Job update(@PathVariable Long id, @Valid @RequestBody JobRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        Job job = find(id);
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.WRITE);
        if (req.chainId() != null && !req.chainId().equals(job.getChainId())) {
            throw new RequeteInvalide("Un job ne change pas d'application");
        }
        Chain proprietaire = chainRepository.findById(job.getChainId())
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + job.getChainId()));
        if (!req.name().equalsIgnoreCase(job.getName())
                && jobRepository.existsByChainIdAndNameIgnoreCase(job.getChainId(), req.name())) {
            throw new ConflictException("Un job « " + req.name() + " » existe déjà dans cette application");
        }
        // modifier un job qui exécute du code, ou en faire un : droit dédié
        if (req.type().executeDuCode() || job.getType().executeDuCode()) {
            auth.assertDroit(job, TypeDroit.JOB, ActionDroit.EXECUTE_CODE);
        }
        // job SUB_CHAIN : cible, droits, cycle et profondeur (chaînes qui l'utilisent) contrôlés avant toute écriture
        sousChaines.verifierJob(id, new SousChaineService.VueJob(req.type(), req.taskPayload(), proprietaire.getEnvironment()));
        verifierAgent(req);
        verifierPorte(req);
        verifierErreurApplication(req);
        verifierSimule(req);
        verifierRessources(req, proprietaire);
        verifierSorties(req);
        String ancienNom = job.getName();
        Integer anciennePriorite = job.getPriorite();
        String ancienneDescription = job.getDescription();
        JobType ancienType = job.getType();
        String ancienPayload = job.getTaskPayload();
        Integer ancienTimeout = job.getTimeoutSeconds();
        Integer ancienRetry = job.getRetryCount();
        Integer ancienDelai = job.getRetryDelaySeconds();
        Boolean ancienActif = job.getEnabled();
        Boolean anciennePropagation = job.getPropagerErreur();
        String anciennesSorties = job.getSorties();
        String ancienAgent = nomDeLAgent(job);
        apply(job, req);
        Job saved = jobRepository.save(job);
        String ressourcesChangees = liensRessources.remplacer(saved, req.ressources());
        String details = new AuditDiff()
                .champ("name", ancienNom, saved.getName())
                .champ("description", ancienneDescription, saved.getDescription())
                .champ("type", ancienType, saved.getType())
                .champMasque("taskPayload modifié", ancienPayload, saved.getTaskPayload())
                .champ("timeoutSeconds", ancienTimeout, saved.getTimeoutSeconds())
                .champ("retryCount", ancienRetry, saved.getRetryCount())
                .champ("retryDelaySeconds", ancienDelai, saved.getRetryDelaySeconds())
                .champ("enabled", ancienActif, saved.getEnabled())
                .champ("propagerErreur", anciennePropagation, saved.getPropagerErreur())
                .champ("sorties", anciennesSorties, saved.getSorties())
                .champ("agent", ancienAgent, nomDeLAgent(saved))
                .champ("priorite", anciennePriorite, saved.getPriorite())
                .champMasque("ressources " + ressourcesChangees, null, ressourcesChangees)
                .resume();
        audit.record("UPDATE_JOB", cible(id), OperatorIdentity.resolve(who), details);
        // le job a changé sans que la version de sa chaîne bouge : indice temps réel (aucun bump : chain.version ne
        // suit que la conception, le client relit les jobs des étapes)
        temps.publier(EvenementTempsReel.chaine(job.getChainId()));
        return saved;
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        Job job = find(id);
        auth.assertDroit(job, TypeDroit.JOB, ActionDroit.WRITE);
        String nom = job.getName();
        AuditService.Contexte contexte = audit.contexteDe(cible(id)); // avant la suppression
        if (jobRepository.aDesRuns(id)) {
            throw new ConflictException("Suppression impossible : des exécutions font référence au job « " + nom + " »");
        }
        jobRepository.oublierLOrigine(List.of(id)); // simple trace d'origine des copies
        jobRepository.deleteById(id);
        audit.record("DELETE_JOB", cible(id), OperatorIdentity.resolve(who),
                "job « " + nom + " » supprimé (id " + id + ")", contexte);
    }

    private static String cible(Long id) {
        return "job " + id;
    }

    private void apply(Job job, JobRequest req) {
        req.appliquerA(job, req.agentId() == null ? null : agentRepository.getReferenceById(req.agentId()));
    }

    /** Job AGENT : agent existant et script absolu ; autre type : pas d'agent (400 sinon, avant toute écriture). */
    /** Job GATE (porte logique) : payload {"operateur":…} valide (400 sinon). */
    private void verifierPorte(JobRequest req) {
        if (req.type() == JobType.GATE) {
            PorteLogique.lire(req.taskPayload());
        }
    }

    /** Sorties déclarées : « NOM=source » par ligne, noms valides (400 sinon). */
    private void verifierSorties(JobRequest req) {
        String probleme = com.homelab.app.scheduler.run.sorties.DeclarationDeSorties.premierProbleme(req.sorties());
        if (probleme != null) {
            throw new RequeteInvalide("Sorties : " + probleme);
        }
    }

    /** Job ERREUR_APPLICATION : payload {"message":…} valide, 500 caractères au plus (400 sinon). */
    private void verifierErreurApplication(JobRequest req) {
        if (req.type() == JobType.ERREUR_APPLICATION) {
            ErreurApplication.lireMessage(req.taskPayload());
        }
    }

    /** Job SIMULE (tests de charge) : réglage {@code scheduler.simulation.enabled} actif et payload valide (400 sinon). */
    private void verifierSimule(JobRequest req) {
        if (req.type() == JobType.SIMULE) {
            com.homelab.app.scheduler.Simulation.verifierActive(properties.getSimulation().isEnabled());
            com.homelab.app.scheduler.Simulation.lire(req.taskPayload());
        }
    }

    /** Ressources du job : existantes, de l'environnement de la chaîne du job, quantités valides (400 sinon, avant toute écriture). */
    private void verifierRessources(JobRequest req, Chain proprietaire) {
        if (req.ressources() == null) {
            return;
        }
        List<String> problemes = liensRessources.problemes(proprietaire.getEnvironmentId(), req.ressources());
        if (!problemes.isEmpty()) {
            throw new RequeteInvalide(String.join(" ; ", problemes));
        }
    }

    private void verifierAgent(JobRequest req) {
        String probleme = validationAgent.probleme(req.type(), req.taskPayload(), req.agentId());
        if (probleme != null) {
            throw new RequeteInvalide(probleme);
        }
    }

    /** Nom de l'agent (le nom n'est pas un secret : il peut figurer dans l'audit), nul sans agent. */
    private static String nomDeLAgent(Job job) {
        return job.getAgent() == null ? null : job.getAgent().getNom();
    }

    private Job find(Long id) {
        return jobRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + id));
    }

}
