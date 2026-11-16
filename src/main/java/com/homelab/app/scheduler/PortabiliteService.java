package com.homelab.app.scheduler;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.time.format.DateTimeFormatter;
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
 * Quand {@code scheduler.publication.proposition-obligatoire} est vrai (défaut), l'import et la promotion ne publient pas :
 * pour chaque chaîne (créée vide si elle n'existe pas) ils valident la conception puis déposent une PROPOSITION
 * ({@link ChainProposalService#proposer}) que le titulaire du droit MEP vérifie et publie depuis l'écran des MEPs.
 * L'instantané de la proposition est au format du brouillon du front ({@link #etatDeBrouillon}). Jamais de valeur de secret
 * dans une proposition : les {@code secretValues} y sont refusées (400).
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
    private final SchedulerProperties properties;
    private final ChainProposalService propositions;
    private final ObjectMapper json;

    public PortabiliteService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                              ChainDependencyRepository dependencyRepository, JobTriggerRepository triggerRepository,
                              VariableRepository variableRepository, AlertRuleRepository alertRuleRepository,
                              EnvironmentRepository environmentRepository, CalendarRepository calendarRepository,
                              AgentRepository agentRepository, ChainDesignService design,
                              ChainController chainController, AppAuth auth, AuditService audit,
                              SchedulerProperties properties, ChainProposalService propositions, ObjectMapper json) {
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
        this.properties = properties;
        this.propositions = propositions;
        this.json = json;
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
        boolean proposition = properties.getPublication().isPropositionObligatoire();
        if (proposition && secretValues != null && !secretValues.isEmpty()) {
            throw new IllegalArgumentException("Proposition obligatoire : une valeur de secret ne peut pas être transmise "
                    + "(l'instantané d'une proposition est lisible des titulaires de MEP). Retirez « secretValues » : un "
                    + "secret déjà présent dans la cible est conservé, sinon créez-le d'abord dans l'environnement cible");
        }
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
                lignes.add(importerChaine(env, c, commentaire, secretValues, who, action, doc.environment(), dryRun, proposition));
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
                                        boolean dryRun, boolean proposition) {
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
        DesignRequest req = requete(chain, env, doc, version, commentaire, secretValues, !creation, proposition);
        String origine = source == null ? "" : " depuis l'environnement " + source;
        if (proposition) {
            // pas de publication : validation complète sans écriture, puis dépôt d'une proposition (sauf dry-run)
            design.validerSansEcrire(chain.getId(), req);
            Long idProposition = null;
            if (!dryRun) {
                idProposition = propositions.proposer(chain.getId(), version, etatDeBrouillon(chain, req), commentaire, who).id();
            }
            audit.record(action, "chain " + chain.getId(), who,
                    "chaîne « " + doc.name() + " » " + (creation ? "créée (vide)" : "inchangée") + ", proposition "
                            + (idProposition == null ? "simulée" : idProposition + " déposée") + origine + " ("
                            + nonNul(doc.steps()).size() + " étape(s), version de départ " + version + ")",
                    chain.getApplication().getCode());
            return new LigneRapport(doc.name(), "PROPOSEE", dryRun ? null : chain.getId(), version,
                    nonNul(doc.steps()).size(), idProposition);
        }
        var resultat = design.publierViaProposition(chain.getId(), req, who);
        audit.record(action, "chain " + chain.getId(), who,
                "chaîne « " + doc.name() + " » " + (creation ? "créée" : "mise à jour")
                        + origine + " (" + nonNul(doc.steps()).size() + " étape(s), version " + resultat.version() + ")",
                chain.getApplication().getCode());
        return new LigneRapport(doc.name(), creation ? "CREEE" : "MISE_A_JOUR", dryRun ? null : chain.getId(),
                resultat.version(), nonNul(doc.steps()).size());
    }

    // ---- Instantané de proposition (format du brouillon du front) ----

    private static final DateTimeFormatter HEURE = DateTimeFormatter.ISO_LOCAL_TIME;

    /**
     * Instantané d'une proposition au format {@code DraftJSON} du front (format 2), celui que l'écran des MEPs relit par
     * {@code Draft.fromJSON} avant de publier par {@code toRequest} : étapes (ref {@code s<id>} pour une étape existante,
     * {@code n<k>} pour une nouvelle ; job = id et/ou champs), liens, puis les trois sections toujours présentes (celles que le
     * document ne décrit pas reprennent l'état publié de la chaîne, donc ne changent pas). Champs nullables écrits en
     * {@code null} explicite (le contrôle de forme du front l'exige). Aucune valeur de secret (valeur absente = « garder »)
     * ni URL de webhook ({@code webhook: "publiee"} = celle de la chaîne).
     */
    ObjectNode etatDeBrouillon(Chain chain, DesignRequest req) {
        ObjectNode etat = json.createObjectNode();
        etat.put("format", 2);
        Map<String, String> refs = new HashMap<>();
        ArrayNode etapes = etat.putArray("steps");
        int n = 0;
        for (StepDesign s : req.steps()) {
            String ref = s.id() != null ? "s" + s.id() : "n" + (++n);
            refs.put(s.ref(), ref);
            ObjectNode e = etapes.addObject();
            e.put("ref", ref);
            if (s.id() != null) {
                e.put("id", s.id());
            }
            e.put("name", s.name());
            JobDesign jd = s.job();
            ObjectNode job = e.putObject("job");
            if (jd.id() != null) {
                job.put("id", jd.id());
            }
            JobRequest f = jd.fields();
            ObjectNode champs = job.putObject("fields");
            champs.put("applicationId", f.applicationId() != null ? f.applicationId() : chain.getApplication().getId());
            champs.put("name", f.name());
            ecrire(champs, "description", f.description());
            champs.put("type", f.type() == null ? null : f.type().name());
            ecrire(champs, "taskPayload", f.taskPayload());
            ecrire(champs, "timeoutSeconds", f.timeoutSeconds());
            ecrire(champs, "retryCount", f.retryCount());
            ecrire(champs, "retryDelaySeconds", f.retryDelaySeconds());
            ecrire(champs, "enabled", f.enabled());
            ecrire(champs, "propagerErreur", f.propagerErreur());
            if (f.agentId() != null) {
                champs.put("agentId", f.agentId());
            }
            if (s.x() != null && s.y() != null) {
                e.put("x", s.x());
                e.put("y", s.y());
            }
        }
        ArrayNode liens = etat.putArray("edges");
        for (DependencyDesign d : req.dependencies()) {
            ObjectNode l = liens.addObject();
            l.put("fromRef", refs.getOrDefault(d.fromRef(), d.fromRef()));
            l.put("toRef", refs.getOrDefault(d.toRef(), d.toRef()));
            l.put("condition", d.condition() == null ? DependencyCondition.ON_SUCCESS.name() : d.condition().name());
        }
        etat.put("nextNew", n + 1);

        ArrayNode declencheurs = etat.putArray("triggers");
        if (req.triggers() != null) {
            int i = 0;
            for (TriggerDesign t : req.triggers()) {
                TriggerRequest f = t.fields();
                declencheur(declencheurs, t.id() != null ? "t" + t.id() : "tn" + (++i), t.id(), f.calendarId(),
                        f.productionDateOffset(), f.scheduleType(), f.cronExpression(), f.cycleSeconds(),
                        f.windowStartTime(), f.windowEndTime(), f.catchUpPolicy(), f.enabled());
            }
        } else {
            for (JobTrigger t : triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).stream()
                    .sorted(Comparator.comparing(JobTrigger::getId)).toList()) {
                declencheur(declencheurs, "t" + t.getId(), t.getId(), t.getCalendar() == null ? null : t.getCalendar().getId(),
                        t.getProductionDateOffset(), t.getScheduleType(), t.getCronExpression(), t.getCycleSeconds(),
                        t.getWindowStartTime(), t.getWindowEndTime(), t.getCatchUpPolicy(), t.getEnabled());
            }
        }
        ArrayNode variables = etat.putArray("variables");
        if (req.variables() != null) {
            int i = 0;
            for (VariableDesign v : req.variables()) {
                boolean secret = Boolean.TRUE.equals(v.secret());
                variable(variables, v.id() != null ? "v" + v.id() : "vn" + (++i), v.id(), v.name(),
                        secret ? null : v.value(), secret);
            }
        } else {
            for (Variable v : variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())) {
                variable(variables, "v" + v.getId(), v.getId(), v.getName(), v.isSecret() ? null : v.getValue(), v.isSecret());
            }
        }
        ObjectNode alerte = etat.putObject("alertRule");
        if (req.alertRule() != null) {
            alerte.put("onFailure", Boolean.TRUE.equals(req.alertRule().onFailure()));
            alerte.put("onOverrun", Boolean.TRUE.equals(req.alertRule().onOverrun()));
            alerte.put("overrunFactor", req.alertRule().overrunFactor());
        } else {
            AlertRule r = alertRuleRepository.findById(chain.getId()).orElse(null);
            alerte.put("onFailure", r != null && r.isOnFailure());
            alerte.put("onOverrun", r != null && r.isOnOverrun());
            alerte.put("overrunFactor", r == null ? java.math.BigDecimal.valueOf(2) : r.getOverrunFactor());
        }
        alerte.putNull("webhookUrl");
        etat.put("webhook", "publiee");
        return etat;
    }

    private static void ecrire(ObjectNode o, String champ, Object valeur) {
        if (valeur == null) {
            return;
        }
        switch (valeur) {
            case String t -> o.put(champ, t);
            case Integer i -> o.put(champ, i);
            case Boolean b -> o.put(champ, b);
            default -> throw new IllegalArgumentException("Type de champ inattendu : " + champ);
        }
    }

    private static void declencheur(ArrayNode out, String cle, Long id, Long calendrier, Integer decalage,
                                    ScheduleType type, String cron, Integer cycle, LocalTime debut, LocalTime fin,
                                    CatchUpPolicy rattrapage, Boolean actif) {
        ObjectNode t = out.addObject();
        t.put("key", cle);
        if (id != null) {
            t.put("id", id);
        }
        ObjectNode f = t.putObject("fields");
        if (calendrier == null) { f.putNull("calendarId"); } else { f.put("calendarId", calendrier); }
        if (decalage == null) { f.putNull("productionDateOffset"); } else { f.put("productionDateOffset", decalage); }
        f.put("scheduleType", type == null ? null : type.name());
        if (cron == null) { f.putNull("cronExpression"); } else { f.put("cronExpression", cron); }
        if (cycle == null) { f.putNull("cycleSeconds"); } else { f.put("cycleSeconds", cycle); }
        if (debut == null) { f.putNull("windowStartTime"); } else { f.put("windowStartTime", debut.withNano(0).format(HEURE)); }
        if (fin == null) { f.putNull("windowEndTime"); } else { f.put("windowEndTime", fin.withNano(0).format(HEURE)); }
        f.put("catchUpPolicy", (rattrapage == null ? CatchUpPolicy.NONE : rattrapage).name());
        f.put("enabled", actif == null || actif);
    }

    private static void variable(ArrayNode out, String cle, Long id, String nom, String valeur, boolean secret) {
        ObjectNode v = out.addObject();
        v.put("key", cle);
        if (id != null) {
            v.put("id", id);
        }
        v.put("name", nom);
        if (valeur == null) { v.putNull("value"); } else { v.put("value", valeur); }
        v.put("secret", secret);
    }

    private DesignRequest requete(Chain chain, Environment env, ChaineDoc doc, long version, String commentaire,
                                  Map<String, String> secretValues, boolean miseAJour, boolean proposition) {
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
            int rang = 0;
            for (VariableDoc v : doc.variables()) {
                String refVariable = "variable:" + rang++;
                Variable ex = existantes.get(v.name());
                boolean secret = Boolean.TRUE.equals(v.secret());
                String valeur = v.value();
                if (valeur == null && secret && ex == null && secretValues != null) {
                    valeur = secretValues.get(v.name());
                }
                if (proposition && secret) {
                    // l'instantané d'une proposition est lisible : jamais de valeur de secret dedans
                    if (valeur != null) {
                        problemes.add(new Problem(refVariable, "value", "Variable secrète « " + v.name() + " » : une valeur de "
                                + "secret ne peut pas figurer dans une proposition (retirez-la du document)"));
                        valeur = null;
                    } else if (ex == null) {
                        problemes.add(new Problem(refVariable, "value", "Variable secrète « " + v.name() + " » absente de la "
                                + "cible : créez-la d'abord dans l'environnement cible (sa valeur ne peut pas figurer dans une "
                                + "proposition), puis relancez"));
                    }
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
