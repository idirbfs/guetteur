package com.homelab.app.scheduler;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainRepositoryParDefautImpl;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.ChainController;
import com.homelab.app.web.DesignDto.AlertRuleDesign;
import com.homelab.app.web.DesignDto.DependencyDesign;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import com.homelab.app.web.DesignDto.TriggerDesign;
import com.homelab.app.web.DesignDto.VariableDesign;
import com.homelab.app.web.DesignValidationException;
import com.homelab.app.web.DesignValidationException.Problem;
import com.homelab.app.web.JobController.JobRequest;
import com.homelab.app.web.PortabiliteDto.AlerteDoc;
import com.homelab.app.web.PortabiliteDto.ChaineDoc;
import com.homelab.app.web.PortabiliteDto.DeclencheurDoc;
import com.homelab.app.web.PortabiliteDto.Document;
import com.homelab.app.web.PortabiliteDto.EtapeDoc;
import com.homelab.app.web.PortabiliteDto.JobDoc;
import com.homelab.app.web.PortabiliteDto.LienDoc;
import com.homelab.app.web.PortabiliteDto.LigneRapport;
import com.homelab.app.web.PortabiliteDto.Rapport;
import com.homelab.app.web.PortabiliteDto.VariableDoc;
import com.homelab.app.web.TriggerController.TriggerRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.homelab.app.web.PortabiliteDto.FORMAT;

/**
 * Export/import YAML de la conception des chaînes et promotion d'un environnement à l'autre.
 * <p>
 * L'import ne réimplémente aucune validation : il traduit le document en {@link DesignRequest} et appelle
 * {@link ChainDesignService#publierViaProposition} (verrou de chaîne, version, validation complète avant écriture,
 * instantané, audit {@code PUBLISH_CHAIN_DESIGN}). Tout le document est appliqué dans une seule transaction.
 * Spec : {@code docs/superpowers/specs/2026-11-16-export-import-promotion-design.md}.
 * Jamais de valeur de secret, de {@code taskPayload} ni d'URL de webhook dans l'audit.
 */
@Service
public class PortabiliteService {

    static final int TAILLE_MAX = 1024 * 1024;

    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory()
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES))
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final EnvironmentRepository environmentRepository;
    private final CalendarRepository calendarRepository;
    private final AgentRepository agentRepository;
    private final ChainDesignService design;
    private final ChainController chainController;
    private final AppAuth auth;
    private final AuditService audit;

    public PortabiliteService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                              ChainDependencyRepository dependencyRepository, JobTriggerRepository triggerRepository,
                              VariableRepository variableRepository, AlertRuleRepository alertRuleRepository,
                              EnvironmentRepository environmentRepository, CalendarRepository calendarRepository,
                              AgentRepository agentRepository, ChainDesignService design,
                              ChainController chainController, AppAuth auth, AuditService audit) {
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
        this.environmentRepository = environmentRepository;
        this.calendarRepository = calendarRepository;
        this.agentRepository = agentRepository;
        this.design = design;
        this.chainController = chainController;
        this.auth = auth;
        this.audit = audit;
    }

    // ---- Export ----

    /** Document d'une chaîne (droit de lecture de la chaîne ; payload des jobs avec {@code JOB:READ} seulement). */
    @Transactional(readOnly = true)
    public Document exporterChaine(Long chainId) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new com.homelab.app.web.ResourceNotFoundException("Chaîne introuvable : " + chainId));
        return new Document(FORMAT, chain.getEnvironmentCode(), List.of(chaineDoc(chain)));
    }

    /** Document de toutes les chaînes lisibles d'un environnement (filtrées par noms si fournis). */
    @Transactional(readOnly = true)
    public Document exporterEnvironnement(String code, List<String> noms) {
        Environment env = environnement(code);
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        List<ChaineDoc> docs = chainRepository.findByEnvironmentIdOrderByName(env.getId()).stream()
                .filter(lisibles::permet)
                .filter(c -> noms == null || noms.isEmpty() || noms.contains(c.getName()))
                .map(this::chaineDoc).toList();
        return new Document(FORMAT, env.getCode(), docs);
    }

    public String versYaml(Document doc) {
        try {
            return yaml.writeValueAsString(doc);
        } catch (Exception e) {
            throw new IllegalStateException("Export YAML impossible", e);
        }
    }

    public Document lireYaml(String texte) {
        if (texte == null || texte.isBlank()) {
            throw new IllegalArgumentException("Document YAML vide");
        }
        if (texte.length() > TAILLE_MAX) {
            throw new IllegalArgumentException("Document YAML trop volumineux (maximum 1 Mio)");
        }
        Document doc;
        try {
            doc = yaml.readValue(texte, Document.class);
        } catch (Exception e) {
            String detail = e.getMessage() == null ? "" : e.getMessage().lines().findFirst().orElse("");
            throw new IllegalArgumentException("Document YAML invalide : " + detail);
        }
        if (doc == null || !FORMAT.equals(doc.format())) {
            throw new IllegalArgumentException("Format non reconnu : « format: " + FORMAT + " » attendu");
        }
        if (doc.chains() == null) {
            throw new IllegalArgumentException("Document sans liste « chains »");
        }
        return doc;
    }

    private ChaineDoc chaineDoc(Chain chain) {
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.READ);
        boolean payloads = auth.possede(chain, TypeDroit.JOB, ActionDroit.READ);
        List<ChainStep> etapes = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())
                .stream().sorted(Comparator.comparing(ChainStep::getOrderHint).thenComparing(ChainStep::getId)).toList();
        Map<Long, String> refs = new HashMap<>();
        Set<String> pris = new HashSet<>();
        for (ChainStep s : etapes) {
            String ref = s.getName();
            for (int n = 2; !pris.add(ref); n++) {
                ref = s.getName() + "#" + n;
            }
            refs.put(s.getId(), ref);
        }
        List<EtapeDoc> steps = etapes.stream().map(s -> {
            Job j = s.getJob();
            JobDoc jd = new JobDoc(j.getName(), j.getDescription(), j.getType() == null ? null : j.getType().name(),
                    payloads ? j.getTaskPayload() : null, j.getTimeoutSeconds(), j.getRetryCount(),
                    j.getRetryDelaySeconds(), j.getEnabled(), j.getPropagerErreur(),
                    j.getAgent() == null ? null : j.getAgent().getNom());
            return new EtapeDoc(refs.get(s.getId()), s.getName(), s.getPosX(), s.getPosY(), jd);
        }).toList();
        List<LienDoc> liens = dependencyRepository.findActiveByChainId(chain.getId()).stream()
                .sorted(Comparator.comparing((ChainDependency d) -> d.getStep().getId())
                        .thenComparing(d -> d.getDependsOnStep().getId()))
                .map(d -> new LienDoc(refs.get(d.getDependsOnStep().getId()), refs.get(d.getStep().getId()),
                        d.getCondition().name()))
                .toList();
        List<DeclencheurDoc> declencheurs = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())
                .stream().sorted(Comparator.comparing(JobTrigger::getId))
                .map(t -> new DeclencheurDoc(t.getScheduleType().name(), t.getCronExpression(), t.getCycleSeconds(),
                        t.getWindowStartTime() == null ? null : t.getWindowStartTime().toString(),
                        t.getWindowEndTime() == null ? null : t.getWindowEndTime().toString(),
                        t.getCalendar() == null ? null : t.getCalendar().getName(),
                        t.getCatchUpPolicy() == null ? null : t.getCatchUpPolicy().name(),
                        t.getProductionDateOffset(), t.getEnabled()))
                .toList();
        List<VariableDoc> variables = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().map(v -> new VariableDoc(v.getName(), v.isSecret(), v.isSecret() ? null : v.getValue()))
                .toList();
        AlerteDoc alerte = alertRuleRepository.findById(chain.getId())
                .map(r -> new AlerteDoc(r.isOnFailure(), r.isOnOverrun(), r.getOverrunFactor())).orElse(null);
        return new ChaineDoc(chain.getName(), chain.getDescription(), chain.getGroupe(), steps, liens, declencheurs,
                variables, alerte);
    }

    // ---- Import ----

    /**
     * Applique le document à l'environnement {@code code} (création ou mise à jour de chaque chaîne par son nom), en une
     * transaction. {@code dryRun} : tout est exécuté (donc validé) puis annulé.
     */
    @Transactional
    public Rapport importer(String code, Document doc, boolean dryRun, String commentaire,
                            Map<String, String> secretValues, String who, String action) {
        Environment env = environnement(code);
        Set<String> noms = new HashSet<>();
        for (ChaineDoc c : doc.chains()) {
            if (c == null || c.name() == null || c.name().isBlank()) {
                throw new IllegalArgumentException("Chaque chaîne du document doit avoir un nom");
            }
            if (!noms.add(c.name())) {
                throw new IllegalArgumentException("Chaîne en double dans le document : " + c.name());
            }
        }
        List<LigneRapport> lignes = new ArrayList<>();
        for (ChaineDoc c : doc.chains()) {
            try {
                lignes.add(importerChaine(env, c, commentaire, secretValues, who, action, doc.environment(), dryRun));
            } catch (DesignValidationException e) {
                if (doc.chains().size() == 1) {
                    throw e;
                }
                throw new DesignValidationException(e.getProblems().stream()
                        .map(p -> new Problem(p.ref(), p.field(), "Chaîne « " + c.name() + " » : " + p.message())).toList());
            }
        }
        if (dryRun) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
        return new Rapport(dryRun, lignes);
    }

    private LigneRapport importerChaine(Environment env, ChaineDoc doc, String commentaire,
                                        Map<String, String> secretValues, String who, String action, String source,
                                        boolean dryRun) {
        Chain existante = chainRepository.findByEnvironmentIdOrderByName(env.getId()).stream()
                .filter(c -> c.getName().equals(doc.name()))
                .filter(c -> !ChainRepositoryParDefautImpl.ENVIRONNEMENT_ANCIEN.equals(env.getCode())
                        || doc.groupe() == null || Objects.equals(doc.groupe(), c.getGroupe()))
                .findFirst().orElse(null);
        boolean creation = existante == null;
        Chain chain = creation
                ? chainController.create(new ChainController.ChainRequest(null, doc.name(), doc.description(),
                        env.getId(), doc.groupe()), who)
                : existante;
        // verrou et version sont pris par la publication ; la version lue ici n'est qu'un point de départ sous la même transaction
        long version = chainRepository.currentVersion(chain.getId());
        DesignRequest req = requete(chain, env, doc, version, commentaire, secretValues, !creation);
        var resultat = design.publierViaProposition(chain.getId(), req, who);
        audit.record(action, "chain " + chain.getId(), who,
                "chaîne « " + doc.name() + " » " + (creation ? "créée" : "mise à jour")
                        + (source == null ? "" : " depuis l'environnement " + source) + " (" + nonNul(doc.steps()).size()
                        + " étape(s), version " + resultat.version() + ")",
                chain.getApplication().getCode());
        return new LigneRapport(doc.name(), creation ? "CREEE" : "MISE_A_JOUR", dryRun ? null : chain.getId(),
                resultat.version(), nonNul(doc.steps()).size());
    }

    private DesignRequest requete(Chain chain, Environment env, ChaineDoc doc, long version, String commentaire,
                                  Map<String, String> secretValues, boolean miseAJour) {
        List<Problem> problemes = new ArrayList<>();
        List<ChainStep> toutes = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId());
        Map<String, ChainStep> etapesActives = toutes.stream().filter(s -> !s.isRetired())
                .collect(Collectors.toMap(ChainStep::getName, Function.identity(), (a, b) -> a));
        Map<String, Job> jobsConnus = new HashMap<>();
        toutes.forEach(s -> jobsConnus.putIfAbsent(s.getJob().getName(), s.getJob()));

        List<StepDesign> steps = new ArrayList<>();
        Set<String> refs = new HashSet<>();
        for (EtapeDoc e : nonNul(doc.steps())) {
            String ref = e.ref() != null ? e.ref() : e.name();
            if (!refs.add(ref)) {
                problemes.add(new Problem("step:" + ref, "ref", "Référence d'étape en double : " + ref));
            }
            JobDoc j = e.job();
            if (j == null) {
                problemes.add(new Problem("step:" + ref, "job", "L'étape n'a pas de job"));
                continue;
            }
            Long agentId = null;
            if (j.agent() != null && !j.agent().isBlank()) {
                agentId = agentRepository.findByNom(j.agent()).map(Agent::getId).orElse(null);
                if (agentId == null) {
                    problemes.add(new Problem("step:" + ref, "agent", "Agent introuvable dans cet environnement : " + j.agent()));
                }
            }
            JobType type = null;
            if (j.type() != null) {
                try {
                    type = JobType.valueOf(j.type());
                } catch (IllegalArgumentException ex) {
                    problemes.add(new Problem("step:" + ref, "type", "Type de job inconnu : " + j.type()));
                }
            }
            JobRequest champs = new JobRequest(null, j.name(), j.description(), type, j.taskPayload(),
                    j.timeoutSeconds(), j.retryCount(), j.retryDelaySeconds(), j.enabled(), agentId, j.propagerErreur());
            ChainStep etape = etapesActives.get(e.name());
            Job jobExistant = miseAJour ? (etape != null ? etape.getJob() : jobsConnus.get(j.name())) : null;
            steps.add(new StepDesign(ref, etape == null ? null : etape.getId(), e.name(),
                    new JobDesign(jobExistant == null ? null : jobExistant.getId(), champs, null, null), e.x(), e.y()));
        }
        List<DependencyDesign> liens = new ArrayList<>();
        for (LienDoc l : nonNul(doc.dependencies())) {
            DependencyCondition cond = null;
            try {
                cond = l.condition() == null ? DependencyCondition.ON_SUCCESS : DependencyCondition.valueOf(l.condition());
            } catch (IllegalArgumentException ex) {
                problemes.add(new Problem("dependency:" + l.from() + "->" + l.to(), "condition",
                        "Condition inconnue : " + l.condition()));
            }
            liens.add(new DependencyDesign(l.from(), l.to(), cond));
        }

        List<TriggerDesign> declencheurs = null;
        if (doc.triggers() != null) {
            declencheurs = declencheurs(chain, env, doc, problemes);
        }
        List<VariableDesign> variables = null;
        if (doc.variables() != null) {
            Map<String, Variable> existantes = variableRepository
                    .findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()).stream()
                    .collect(Collectors.toMap(Variable::getName, Function.identity(), (a, b) -> a));
            variables = new ArrayList<>();
            for (VariableDoc v : doc.variables()) {
                Variable ex = existantes.get(v.name());
                boolean secret = Boolean.TRUE.equals(v.secret());
                String valeur = v.value();
                if (valeur == null && secret && ex == null && secretValues != null) {
                    valeur = secretValues.get(v.name());
                }
                variables.add(new VariableDesign(ex == null ? null : ex.getId(), v.name(), valeur, secret));
            }
        }
        AlertRuleDesign alerte = null;
        if (doc.alertRule() != null) {
            // le webhook de la cible est conservé tel quel : il n'est ni exporté ni écrasé
            String webhook = alertRuleRepository.findById(chain.getId()).map(AlertRule::getWebhookUrl).orElse(null);
            AlerteDoc a = doc.alertRule();
            alerte = new AlertRuleDesign(a.onFailure(), a.onOverrun(), a.overrunFactor(), webhook);
        }
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        return new DesignRequest(version, commentaire, steps, liens, declencheurs, variables, alerte);
    }

    private List<TriggerDesign> declencheurs(Chain chain, Environment env, ChaineDoc doc, List<Problem> problemes) {
        List<JobTrigger> existants = new ArrayList<>(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()));
        Map<String, Calendar> calendriers = calendarRepository.findByEnvironment_IdOrderByName(env.getId()).stream()
                .collect(Collectors.toMap(Calendar::getName, Function.identity(), (a, b) -> a));
        List<TriggerDesign> resultat = new ArrayList<>();
        int i = 0;
        for (DeclencheurDoc d : doc.triggers()) {
            String ref = "trigger:" + i++;
            ScheduleType type = null;
            try {
                type = ScheduleType.valueOf(d.scheduleType());
            } catch (IllegalArgumentException | NullPointerException ex) {
                problemes.add(new Problem(ref, "scheduleType", "Type de déclencheur inconnu : " + d.scheduleType()));
            }
            CatchUpPolicy rattrapage = null;
            try {
                rattrapage = d.catchUpPolicy() == null ? null : CatchUpPolicy.valueOf(d.catchUpPolicy());
            } catch (IllegalArgumentException ex) {
                problemes.add(new Problem(ref, "catchUpPolicy", "Politique de rattrapage inconnue : " + d.catchUpPolicy()));
            }
            Long calendrier = null;
            if (d.calendar() != null && !d.calendar().isBlank()) {
                Calendar c = calendriers.get(d.calendar());
                if (c == null) {
                    problemes.add(new Problem(ref, "calendar", "Calendrier introuvable dans cet environnement : " + d.calendar()));
                } else {
                    calendrier = c.getId();
                }
            }
            LocalTime debut = heure(d.windowStartTime(), ref, "windowStartTime", problemes);
            LocalTime fin = heure(d.windowEndTime(), ref, "windowEndTime", problemes);
            final ScheduleType t = type;
            JobTrigger repris = existants.stream().filter(x -> x.getScheduleType() == t
                    && Objects.equals(x.getCronExpression(), d.cronExpression())
                    && Objects.equals(x.getCycleSeconds(), d.cycleSeconds())).findFirst().orElse(null);
            if (repris != null) {
                existants.remove(repris);
            }
            resultat.add(new TriggerDesign(repris == null ? null : repris.getId(),
                    new TriggerRequest(chain.getId(), calendrier, d.productionDateOffset(), type, d.cronExpression(),
                            d.cycleSeconds(), debut, fin, rattrapage, d.enabled())));
        }
        return resultat;
    }

    private static LocalTime heure(String texte, String ref, String champ, List<Problem> problemes) {
        if (texte == null || texte.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(texte);
        } catch (DateTimeParseException e) {
            problemes.add(new Problem(ref, champ, "Heure invalide (HH:mm attendu) : " + texte));
            return null;
        }
    }

    private static <T> List<T> nonNul(List<T> l) {
        return l == null ? List.of() : l;
    }

    // ---- Promotion ----

    /** Promotion d'une chaîne vers l'environnement {@code cible} : exporte puis importe, dans une transaction. */
    @Transactional
    public Rapport promouvoirChaine(Long chainId, String cible, boolean dryRun, String commentaire,
                                    Map<String, String> secretValues, String who) {
        Document doc = exporterChaine(chainId);
        return promouvoir(doc, cible, dryRun, commentaire, secretValues, who);
    }

    @Transactional
    public Rapport promouvoirEnvironnement(String source, String cible, List<String> noms, boolean dryRun,
                                           String commentaire, Map<String, String> secretValues, String who) {
        Document doc = exporterEnvironnement(source, noms);
        return promouvoir(doc, cible, dryRun, commentaire, secretValues, who);
    }

    private Rapport promouvoir(Document doc, String cible, boolean dryRun, String commentaire,
                               Map<String, String> secretValues, String who) {
        if (cible == null || cible.isBlank()) {
            throw new IllegalArgumentException("Environnement cible obligatoire (« to »)");
        }
        if (cible.equals(doc.environment())) {
            throw new IllegalArgumentException("La source et la cible sont le même environnement : " + cible);
        }
        return importer(cible, doc, dryRun, commentaire, secretValues, who, "PROMOTE_CHAIN");
    }

    private Environment environnement(String code) {
        return environmentRepository.findByCode(code)
                .orElseThrow(() -> new com.homelab.app.web.ResourceNotFoundException("Environnement introuvable : " + code));
    }
}
