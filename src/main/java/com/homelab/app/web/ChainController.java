package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.SousChaineService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Tag(name = "Applications", description = "Applications (chaînes) : lecture, modification, étapes et dépendances")
@RestController
@RequestMapping("/api/v1/chains")
public class ChainController {

    /**
     * {@code environmentId} : environnement de l'application, obligatoire à la création (400 sinon) ; à la modification,
     * absent = inchangé, différent = déplacement (droit global ENVIRONNEMENT:WRITE, 409 si des liens deviendraient
     * inter-environnements).
     */
    public record ChainRequest(@NotBlank String name, String description, Long environmentId,
                               Integer maxProductionsSimultanees) {
        public ChainRequest(String name, String description, Long environmentId) {
            this(name, description, environmentId, null);
        }
    }

    /** Limite de productions simultanées : valeur choisie, plafond applicable, limite réellement appliquée. */
    public record LimiteProductionsVue(int choisie, int plafond, int effective) {
    }

    /** Application et sa limite calculée (lecture seule) ; les champs de la chaîne sont inchangés. */
    public record ChaineVue(@com.fasterxml.jackson.annotation.JsonUnwrapped Chain chaine, LimiteProductionsVue limiteProductions) {
    }

    private ChaineVue vue(Chain c) {
        int choisie = c.getMaxProductionsSimultanees() == null ? 1 : c.getMaxProductionsSimultanees();
        return new ChaineVue(c, new LimiteProductionsVue(choisie, limites.plafond(c), limites.effective(c)));
    }

    public record StepRequest(@NotNull Long jobId, @NotBlank String name, Integer orderHint) {
    }

    public record DependencyRequest(@NotNull Long stepId, @NotNull Long dependsOnStepId, DependencyCondition condition) {
    }

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobRepository jobRepository;
    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final ChainVersionRepository versionRepository;
    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;
    private final AppAuth auth;
    private final EnvironmentRepository environmentRepository;
    private final com.homelab.app.scheduler.ChainLinkService liensDeLApplication;
    private final AuditService audit;
    private final com.homelab.app.scheduler.limites.LimitesProductions limites;
    private final SousChaineService sousChaines;
    private final PublicateurTempsReel temps;
    private final com.homelab.app.securite.CatalogueDroits catalogueDroits;

    /** Productions de la chaîne encore dans le magasin d'exécution (mode redis seulement ; absent en mode postgres). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.archive.HistoriqueRedis historiqueRedis;

    /** Productions anticipées de la chaîne : supprimées avant la chaîne (clé étrangère). */
    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.scheduler.ProductionsAnticipees anticipees;

    public ChainController(ChainRepository chainRepository, ChainStepRepository stepRepository,
                           ChainDependencyRepository dependencyRepository, JobRepository jobRepository,
                           JobTriggerRepository triggerRepository,
                           VariableRepository variableRepository, AlertRuleRepository alertRuleRepository,
                           ChainVersionRepository versionRepository, RunRepository runRepository,
                           AppAuth auth, AuditService audit, SousChaineService sousChaines,
                           PublicateurTempsReel temps, EnvironmentRepository environmentRepository,
                           com.homelab.app.scheduler.ChainLinkService liensDeLApplication,
                           com.homelab.app.securite.CatalogueDroits catalogueDroits,
                           ProductionRepository productionRepository,
                           com.homelab.app.scheduler.limites.LimitesProductions limites) {
        this.limites = limites;
        this.catalogueDroits = catalogueDroits;
        this.productionRepository = productionRepository;
        this.environmentRepository = environmentRepository;
        this.liensDeLApplication = liensDeLApplication;
        this.sousChaines = sousChaines;
        this.temps = temps;
        this.runRepository = runRepository;
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.jobRepository = jobRepository;
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
        this.versionRepository = versionRepository;
        this.auth = auth;
        this.audit = audit;
    }

    // ---- Chaînes ----

    @GetMapping
    public List<ChaineVue> list(@RequestParam(required = false) Long environmentId) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        if (environmentId != null) {
            Environment env = environmentRepository.findById(environmentId)
                    .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + environmentId));
            List<Chain> chaines = chainRepository.findByEnvironmentIdOrderByName(env.getId());
            // seules les applications lisibles ; aucune lisible dans un environnement non vide = refus
            List<Chain> lisiblesDeLEnvironnement = chaines.stream().filter(lisibles::permet).collect(Collectors.toList());
            if (lisiblesDeLEnvironnement.isEmpty() && !chaines.isEmpty()) {
                auth.assertDroit(chaines.get(0), TypeDroit.CHAINE, ActionDroit.READ);
            }
            return lisiblesDeLEnvironnement.stream().map(this::vue).collect(Collectors.toList());
        }
        return chainRepository.findAll().stream()
                .filter(lisibles::permet)
                .map(this::vue)
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public ChaineVue get(@PathVariable Long id) {
        Chain chain = findChain(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.READ);
        return vue(chain);
    }

    @PostMapping
    @Transactional
    public ChaineVue create(@Valid @RequestBody ChainRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        if (req.environmentId() == null) {
            throw new RequeteInvalide("environmentId est obligatoire : une application se crée dans un environnement");
        }
        Environment env = environmentRepository.findById(req.environmentId())
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + req.environmentId()));
        auth.assertDroit(env, TypeDroit.CHAINE, ActionDroit.WRITE); // droit d'environnement
        Chain chain = new Chain();
        chain.setEnvironment(env);
        verifierNomLibre(env, req.name(), null);
        chain.setName(req.name());
        chain.setDescription(req.description());
        if (req.maxProductionsSimultanees() != null) {
            verifierLimite(chain, req.maxProductionsSimultanees());
            chain.setMaxProductionsSimultanees(req.maxProductionsSimultanees());
        }
        Chain saved = chainRepository.save(chain);
        catalogueDroits.chaineCreee(saved); // droits de l'application (APP:<id>), donnés aux profils système
        audit.record("CREATE_CHAIN", chainTarget(saved.getId()), OperatorIdentity.resolve(who),
                "chaîne « " + saved.getName() + " » créée");
        temps.publier(EvenementTempsReel.chaine(saved.getId(), env.getCode()));
        return vue(saved);
    }

    @PutMapping("/{id}")
    @Transactional
    public ChaineVue update(@PathVariable Long id, @Valid @RequestBody ChainRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        Chain chain = findChain(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        String ancienNom = chain.getName();
        String ancienneDescription = chain.getDescription();
        Long environnementAvant = chain.getEnvironmentId();
        if (req.environmentId() != null && !req.environmentId().equals(chain.getEnvironmentId())) {
            auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE); // déplacer une application entre environnements
            Environment destination = environmentRepository.findById(req.environmentId())
                    .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + req.environmentId()));
            List<String> liens = liensDeLApplication.liensQuiSeraientInterEnvironnements(chain, destination.getId());
            if (!liens.isEmpty()) {
                throw new ConflictException("Déplacement refusé : « " + chain.getName() + " » a des liens avec des applications "
                        + "de son environnement d'origine, supprimez-les d'abord : " + String.join(" ; ", liens));
            }
            chain.setEnvironment(destination);
        }
        if (!Objects.equals(ancienNom, req.name()) || !Objects.equals(chain.getEnvironmentId(), environnementAvant)) {
            verifierNomLibre(chain.getEnvironment(), req.name(), chain.getId());
        }
        Integer limiteAvant = chain.getMaxProductionsSimultanees();
        if (req.maxProductionsSimultanees() != null && !req.maxProductionsSimultanees().equals(limiteAvant)) {
            verifierLimite(chain, req.maxProductionsSimultanees());
            chain.setMaxProductionsSimultanees(req.maxProductionsSimultanees());
        }
        chain.setName(req.name());
        chain.setDescription(req.description());
        Chain saved = chainRepository.save(chain);
        String details = new AuditDiff()
                .champ("name", ancienNom, saved.getName())
                .champ("description", ancienneDescription, saved.getDescription())
                .champ("environmentId", environnementAvant, saved.getEnvironmentId())
                .resume();
        audit.record("UPDATE_CHAIN", chainTarget(id), OperatorIdentity.resolve(who),
                "chaîne « " + saved.getName() + " » modifiée : " + details);
        if (!Objects.equals(limiteAvant, saved.getMaxProductionsSimultanees())) {
            audit.record("UPDATE_LIMITE_PRODUCTIONS", chainTarget(id), OperatorIdentity.resolve(who),
                    "limite de productions simultanées de « " + saved.getName() + " » " + limiteAvant + " → "
                            + saved.getMaxProductionsSimultanees());
        }
        temps.publier(EvenementTempsReel.chaine(id, saved.getEnvironmentCode()));
        return vue(saved);
    }

    /** Entier de 1 à 1 000 et au plus égal au plafond qui s'applique à l'application (400 sinon). */
    private void verifierLimite(Chain chain, int valeur) {
        if (valeur < 1 || valeur > 1000) {
            throw new RequeteInvalide("maxProductionsSimultanees doit être un entier compris entre 1 et 1000");
        }
        int plafond = limites.plafond(chain);
        if (valeur > plafond) {
            throw new RequeteInvalide("maxProductionsSimultanees (" + valeur + ") dépasse le plafond applicable à « "
                    + chain.getName() + " » : " + plafond);
        }
    }

    /** Valeur de {@code ?historique=} qui autorise la suppression des productions et runs de l'application. */
    static final String SUPPRIMER_HISTORIQUE = "supprimer";

    /**
     * Supprime l'application. Ses exécutions (productions, runs) sont de l'historique : sans
     * {@code ?historique=supprimer}, une application qui en a répond 409 (jamais 500, #121) ; avec, elles sont
     * supprimées dans la même transaction, sauf si une production est encore {@code PENDING}/{@code RUNNING} (409).
     */
    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestParam(value = "historique", required = false) String historique,
                       @RequestHeader(value = "X-Operator", required = false) String who) {
        if (historique != null && !SUPPRIMER_HISTORIQUE.equals(historique)) {
            throw new RequeteInvalide("historique : seule la valeur « " + SUPPRIMER_HISTORIQUE + " » est acceptée");
        }
        Chain chain = findChainForUpdate(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        String nom = chain.getName();
        anticipees.annulerPourChaine(id); // productions créées d'avance, jamais démarrées : sans elles la chaîne reste supprimable
        String historiqueSupprime = supprimerLHistorique(id, historique != null);
        // les déclencheurs de la chaîne ne survivent pas (pas de clé étrangère : ils deviendraient orphelins)
        triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, id));
        dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(id));
        stepRepository.deleteAll(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(id));
        supprimerLesJobsDeLaChaine(id);
        variableRepository.deleteByScopeAndScopeId(VariableScope.CHAIN, id);
        // clé étrangère sans cascade : la règle d'alerte bloquerait sinon la suppression
        alertRuleRepository.deleteById(id);
        // clé étrangère sans cascade : les instantanés de versions sont supprimés avant la chaîne
        versionRepository.deleteByChainId(id);
        chainRepository.deleteById(id);
        catalogueDroits.porteeSupprimee(); // les droits APP:<id> partent par cascade ; invalide les caches
        audit.record("DELETE_CHAIN", chainTarget(id), OperatorIdentity.resolve(who),
                "chaîne « " + nom + " » supprimée" + historiqueSupprime,
                new AuditService.Contexte(chain.getEnvironmentCode(), id));
        // le code d'environnement est fourni : la chaîne n'existera plus quand l'événement sera diffusé
        temps.publier(EvenementTempsReel.chaine(id, chain.getEnvironmentCode()));
    }

    /**
     * Jobs de la chaîne, paginés : jobs de ses étapes non retirées (hors portes logiques), recherche insensible à
     * la casse sur le nom et la description ({@code q}), tri par nom. Enveloppe {items, page, size, total}.
     */
    @GetMapping("/{id}/jobs")
    @Transactional(readOnly = true)
    public PageResponse<Job> jobs(@PathVariable Long id, @RequestParam(required = false) Integer page,
                                  @RequestParam(required = false) Integer size, @RequestParam(required = false) String q) {
        Chain chain = findChain(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.READ);
        auth.assertDroit(chain, TypeDroit.JOB, ActionDroit.READ);
        String motif = "%" + (q == null ? "" : q.trim().toLowerCase()) + "%";
        return PageResponse.of(jobRepository.rechercherParChaine(id, motif, PageResponse.pageable(page, size,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Order.asc("name").ignoreCase(),
                        org.springframework.data.domain.Sort.Order.asc("id")))));
    }

    // ---- Étapes ----

    @GetMapping("/{id}/steps")
    public List<ChainStep> steps(@PathVariable Long id, @RequestParam(defaultValue = "false") boolean includeRetired) {
        auth.assertDroit(findChain(id), TypeDroit.CHAINE, ActionDroit.READ);
        return includeRetired
                ? stepRepository.findByChainIdOrderByOrderHintAscNameAsc(id)
                : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(id);
    }

    @PostMapping("/{id}/steps")
    @Transactional
    public ChainStep addStep(@PathVariable Long id, @Valid @RequestBody StepRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        Chain chain = findChainForUpdate(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        Job job = jobRepository.findById(req.jobId())
                .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + req.jobId()));
        verifierJobDeLaChaine(chain, job);
        sousChaines.verifierEtape(chain, job); // job SUB_CHAIN : cible, droits, cycle, profondeur (400 sinon)
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(req.name());
        step.setOrderHint(req.orderHint() != null ? req.orderHint() : 0);
        ChainStep saved = stepRepository.save(step);
        chainRepository.bumpVersion(id);
        audit.record("CREATE_STEP", chainTarget(id), OperatorIdentity.resolve(who),
                "étape « " + saved.getName() + " » ajoutée (job " + job.getId() + ")");
        return saved;
    }

    @PutMapping("/{id}/steps/{stepId}")
    @Transactional
    public ChainStep updateStep(@PathVariable Long id, @PathVariable Long stepId, @Valid @RequestBody StepRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        Chain chain = findChainForUpdate(id);
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        ChainStep step = findStep(id, stepId);
        if (step.isRetired()) {
            throw new RequeteInvalide("L'étape « " + step.getName()
                    + " » est retirée (conservée pour l'historique) : elle ne peut plus être modifiée");
        }
        if (!step.getJob().getId().equals(req.jobId())) {
            Job job = jobRepository.findById(req.jobId())
                    .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + req.jobId()));
            verifierJobDeLaChaine(chain, job);
            sousChaines.verifierEtape(chain, job);
            step.setJob(job);
        }
        step.setName(req.name());
        if (req.orderHint() != null) {
            step.setOrderHint(req.orderHint());
        }
        ChainStep saved = stepRepository.save(step);
        chainRepository.bumpVersion(id);
        audit.record("UPDATE_STEP", chainTarget(id), OperatorIdentity.resolve(who),
                "étape « " + saved.getName() + " » modifiée (job " + saved.getJob().getId() + ")");
        return saved;
    }

    @DeleteMapping("/{id}/steps/{stepId}")
    @Transactional
    public void deleteStep(@PathVariable Long id, @PathVariable Long stepId, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroit(findChainForUpdate(id), TypeDroit.CHAINE, ActionDroit.WRITE);
        ChainStep step = findStep(id, stepId);
        String nom = step.getName();
        if (runRepository.existsByChainStepId(stepId)) {
            // étape avec historique : retirée (comme à la publication), ses liens sont conservés pour le
            // graphe des productions passées ; une suppression physique échouerait sur run.chain_step_id
            step.setRetired(true);
            stepRepository.save(step);
            chainRepository.bumpVersion(id);
            audit.record("DELETE_STEP", chainTarget(id), OperatorIdentity.resolve(who),
                    "étape « " + nom + " » retirée (elle a des runs, conservée pour l'historique)");
            return;
        }
        dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(id).stream()
                .filter(dep -> dep.getStep().getId().equals(stepId) || dep.getDependsOnStep().getId().equals(stepId))
                .toList());
        stepRepository.delete(step);
        chainRepository.bumpVersion(id);
        audit.record("DELETE_STEP", chainTarget(id), OperatorIdentity.resolve(who),
                "étape « " + nom + " » supprimée");
    }

    // ---- Dépendances ----

    @GetMapping("/{id}/dependencies")
    public List<ChainDependency> dependencies(@PathVariable Long id,
                                              @RequestParam(defaultValue = "false") boolean includeRetired) {
        auth.assertDroit(findChain(id), TypeDroit.CHAINE, ActionDroit.READ);
        return includeRetired
                ? dependencyRepository.findByStepChainId(id)
                : dependencyRepository.findActiveByChainId(id);
    }

    @PostMapping("/{id}/dependencies")
    @Transactional
    public ChainDependency addDependency(@PathVariable Long id, @Valid @RequestBody DependencyRequest req,
                                         @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroit(findChainForUpdate(id), TypeDroit.CHAINE, ActionDroit.WRITE);
        ChainStep step = findStep(id, req.stepId());
        ChainStep dependsOn = findStep(id, req.dependsOnStepId());
        if (step.isRetired() || dependsOn.isRetired()) {
            throw new RequeteInvalide("Une étape retirée ne peut pas porter ni recevoir de dépendance");
        }
        if (step.getId().equals(dependsOn.getId())) {
            throw new RequeteInvalide("Une étape ne peut pas dépendre d'elle-même");
        }
        if (createsCycle(id, step.getId(), dependsOn.getId())) {
            throw new RequeteInvalide("Cette dépendance créerait un cycle dans la chaîne");
        }
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(dependsOn);
        dep.setCondition(req.condition() != null ? req.condition() : DependencyCondition.ON_SUCCESS);
        ChainDependency saved = dependencyRepository.save(dep);
        chainRepository.bumpVersion(id);
        audit.record("CREATE_DEPENDENCY", chainTarget(id), OperatorIdentity.resolve(who),
                "dépendance « " + step.getName() + " » après « " + dependsOn.getName() + " » ("
                        + saved.getCondition() + ") ajoutée");
        return saved;
    }

    @DeleteMapping("/{id}/dependencies/{depId}")
    @Transactional
    public void deleteDependency(@PathVariable Long id, @PathVariable Long depId, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroit(findChainForUpdate(id), TypeDroit.CHAINE, ActionDroit.WRITE);
        ChainDependency dep = dependencyRepository.findById(depId)
                .orElseThrow(() -> new ResourceNotFoundException("Dépendance introuvable : " + depId));
        String resume = "dépendance « " + dep.getStep().getName() + " » après « " + dep.getDependsOnStep().getName()
                + " » (" + dep.getCondition() + ") supprimée";
        dependencyRepository.delete(dep);
        chainRepository.bumpVersion(id);
        audit.record("DELETE_DEPENDENCY", chainTarget(id), OperatorIdentity.resolve(who), resume);
    }

    /**
     * Vrai si ajouter « stepId dépend de dependsOnStepId » ferme un cycle, c'est-à-dire si
     * dependsOnStepId dépend déjà (directement ou non) de stepId. Parcours en profondeur.
     */
    private boolean createsCycle(Long chainId, Long stepId, Long dependsOnStepId) {
        Map<Long, List<Long>> prerequis = new HashMap<>();
        for (ChainDependency d : dependencyRepository.findActiveByChainId(chainId)) {
            prerequis.computeIfAbsent(d.getStep().getId(), k -> new ArrayList<>())
                    .add(d.getDependsOnStep().getId());
        }
        Set<Long> visites = new HashSet<>();
        Deque<Long> pile = new ArrayDeque<>();
        pile.push(dependsOnStepId);
        while (!pile.isEmpty()) {
            Long courant = pile.pop();
            if (courant.equals(stepId)) {
                return true;
            }
            if (visites.add(courant)) {
                prerequis.getOrDefault(courant, List.of()).forEach(pile::push);
            }
        }
        return false;
    }

    /** 409 si une autre application de l'environnement porte déjà ce nom (unicité par environnement). */
    private void verifierNomLibre(Environment env, String nom, Long sauf) {
        boolean pris = chainRepository.findByEnvironmentIdOrderByName(env.getId()).stream()
                .anyMatch(c -> c.getName().equals(nom) && !c.getId().equals(sauf));
        if (pris) {
            throw new ConflictException("Une application nommée « " + nom + " » existe déjà dans cet environnement");
        }
    }

    private static String chainTarget(Long id) {
        return "chain " + id;
    }

    private Chain findChain(Long id) {
        return chainRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }

    /**
     * Chaîne lue avec verrou de ligne (FOR UPDATE), en toute première instruction des écritures sur ses
     * étapes et liens : même ordre que la publication, le tick et les actions opérateur (chaîne d'abord,
     * puis étapes, liens, productions), donc pas d'interblocage entre ces chemins.
     */
    private Chain findChainForUpdate(Long id) {
        return chainRepository.lockById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }

    private ChainStep findStep(Long chainId, Long stepId) {
        ChainStep step = stepRepository.findById(stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Étape introuvable : " + stepId));
        if (!step.getChain().getId().equals(chainId)) {
            throw new ResourceNotFoundException("Étape " + stepId + " n'appartient pas à la chaîne " + chainId);
        }
        return step;
    }

    /**
     * Les jobs appartiennent à la chaîne (V43) : ils partent avec elle, ainsi que leurs déclencheurs {@code JOB} (pas de
     * clé étrangère) ; leurs ressources partent en cascade et les exemplaires qui en dérivent perdent leur origine.
     */
    /**
     * Productions et runs de la chaîne : 409 s'il y en a et que la suppression de l'historique n'est pas demandée,
     * ou si une production est encore active ; sinon supprimés (avant les étapes et les jobs qu'ils désignent).
     * Rend le complément du message d'audit (vide sans historique).
     */
    private String supprimerLHistorique(Long chaineId, boolean demande) {
        long productions = productionRepository.compterDeLaChaine(chaineId);
        // mode redis : les productions encore dans le magasin (actives, ou terminées non archivées) comptent aussi
        var redis = historiqueRedis == null ? com.homelab.app.execution.archive.HistoriqueRedis.Compte.VIDE
                : historiqueRedis.compter(chaineId);
        if (productions + redis.productions() == 0) {
            return "";
        }
        if (!demande) {
            long runs = productionRepository.compterLesRunsDeLaChaine(chaineId);
            throw new ConflictException("Suppression impossible : l'application a " + (productions + redis.productions())
                    + " production(s) et " + (runs + redis.runs()) + " exécution(s) de job. Pour les supprimer avec elle, "
                    + "relancer avec ?historique=" + SUPPRIMER_HISTORIQUE);
        }
        long actives = productionRepository.compterActivesDeLaChaine(chaineId) + redis.actives();
        if (actives > 0) {
            throw new ConflictException("Suppression impossible : " + actives
                    + " production(s) de l'application sont en attente ou en cours ; les arrêter d'abord");
        }
        int runs = productionRepository.supprimerLesRunsDeLaChaine(chaineId);
        productionRepository.supprimerVariablesDeLaChaine(chaineId); // plus de cascade (V49)
        productionRepository.detacherWebhooksDeLaChaine(chaineId);
        int supprimees = productionRepository.supprimerLesProductionsDeLaChaine(chaineId);
        if (redis.productions() > 0) {
            historiqueRedis.supprimerApresCommit(chaineId); // purge du magasin après le commit seulement
        }
        return " avec son historique (" + (supprimees + redis.productions()) + " production(s), "
                + (runs + redis.runs()) + " run(s))";
    }

    private void supprimerLesJobsDeLaChaine(Long chaineId) {
        List<Job> jobs = jobRepository.findByChainIdOrderByName(chaineId);
        for (Job job : jobs) {
            triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.JOB, job.getId()));
        }
        if (!jobs.isEmpty()) {
            // run.job_id n'a pas de cascade : des runs d'une autre application peuvent désigner un job original de cette chaîne
            List<Long> ids = jobs.stream().map(Job::getId).toList();
            List<String> ailleurs = jobRepository.nomsDesJobsUtilisesAilleurs(ids, chaineId);
            if (!ailleurs.isEmpty()) {
                throw new ConflictException("Suppression impossible : des exécutions d'une autre application font référence "
                        + "au job « " + ailleurs.get(0) + " » de cette application"
                        + (ailleurs.size() > 1 ? " (et à " + (ailleurs.size() - 1) + " autre(s) job(s))" : ""));
            }
            List<String> avecRuns = jobRepository.nomsDesJobsAvecRuns(ids);
            if (!avecRuns.isEmpty()) {
                throw new ConflictException("Suppression impossible : des exécutions font référence au job « "
                        + avecRuns.get(0) + " » de cette application");
            }
            jobRepository.oublierLOrigine(jobs.stream().map(Job::getId).toList());
            jobRepository.deleteAll(jobs);
        }
    }

    /** Un job appartient à une seule application : une étape ne vise que les jobs de sa propre chaîne (400 sinon). */
    private static void verifierJobDeLaChaine(Chain chain, Job job) {
        if (!chain.getId().equals(job.getChainId())) {
            throw new RequeteInvalide("Le job « " + job.getName()
                    + " » appartient à une autre application : une étape ne peut utiliser que les jobs de sa propre application");
        }
    }
}
