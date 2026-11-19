package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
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
import com.homelab.app.web.TriggerController.TriggerRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reconstruit, à partir d'un instantané ({@link ChainSnapshotService}) et de l'état courant de la chaîne,
 * l'état voulu à republier ({@link DesignRequest}) pour un retour arrière. Lectures seules : la validation et
 * l'application restent celles de la publication. À appeler sous le verrou de la chaîne (après le CAS de
 * version). Les règles (étapes retirées, jobs partagés ou supprimés, secrets, webhook, règle d'alerte) sont
 * décrites dans {@code docs/superpowers/specs/2026-11-09-versions-serveur-design.md} §5. Les problèmes de
 * reconstruction sont levés ensemble ({@link DesignValidationException}) avant toute validation.
 */
@Component
class ReconstructeurDeConception {

    /** Que faire d'un job partagé avec une autre chaîne dont les champs ont changé depuis la version. */
    enum JobsPartages {
        REFUSE, MODIFY, DUPLICATE;

        /** Nul = {@link #REFUSE} ; {@code null} renvoyé pour une valeur inconnue. */
        static JobsPartages de(String valeur) {
            if (valeur == null || valeur.isBlank()) {
                return REFUSE;
            }
            for (JobsPartages p : values()) {
                if (p.name().equalsIgnoreCase(valeur.trim())) {
                    return p;
                }
            }
            return null;
        }
    }

    private static final String REF_ETAPE = "step:";

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final JobRepository jobRepository;
    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final ConnexionRepository connexionRepository;
    private final AgentRepository agentRepository;
    private final ObjectMapper json;
    private final LiensRessourcesJob liensRessources;

    ReconstructeurDeConception(ChainRepository chainRepository, ChainStepRepository stepRepository,
                               JobRepository jobRepository,
                               JobTriggerRepository triggerRepository, VariableRepository variableRepository,
                               AlertRuleRepository alertRuleRepository, ConnexionRepository connexionRepository,
                               AgentRepository agentRepository, ObjectMapper json, LiensRessourcesJob liensRessources) {
        this.liensRessources = liensRessources;
        this.agentRepository = agentRepository;
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.jobRepository = jobRepository;
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
        this.connexionRepository = connexionRepository;
        this.json = json;
    }

    /**
     * L'état voulu de la version {@code numeroSource}. Les avertissements non bloquants s'ajoutent à
     * {@code avertissements} ; les problèmes bloquants sont levés ensemble.
     */
    DesignRequest reconstruire(Chain chain, JsonNode instantane, long numeroSource, long versionAttendue,
                               JobsPartages politique, Map<String, String> secretValues,
                               List<String> avertissements) {
        List<Problem> problemes = new ArrayList<>();
        Map<Long, ChainStep> actives = stepRepository
                .findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()).stream()
                .collect(Collectors.toMap(ChainStep::getId, Function.identity()));
        Map<Long, JsonNode> jobsInstantane = new HashMap<>();
        instantane.path("jobs").forEach(j -> jobsInstantane.put(j.path("id").asLong(), j));

        List<StepDesign> etapes = new ArrayList<>();
        Set<Long> jobsSignales = new HashSet<>();
        for (JsonNode s : instantane.path("steps")) {
            long idInstantane = s.path("id").asLong();
            String ref = REF_ETAPE + idInstantane;
            ChainStep existante = actives.get(idInstantane);
            JobDesign job = reconstruireJob(chain, ref, s.path("jobId").asLong(), jobsInstantane, politique,
                    numeroSource, problemes, avertissements, jobsSignales);
            etapes.add(new StepDesign(ref, existante == null ? null : existante.getId(), s.path("name").asText(), job));
        }
        List<DependencyDesign> liens = new ArrayList<>();
        for (JsonNode d : instantane.path("dependencies")) {
            String de = REF_ETAPE + d.path("dependsOnStepId").asLong();
            String vers = REF_ETAPE + d.path("stepId").asLong();
            DependencyCondition condition = valeur(DependencyCondition.class, d.path("condition").asText(null));
            if (condition == null) {
                problemes.add(new Problem(de + ">" + vers, "condition", "Condition de lien inconnue dans la version "
                        + numeroSource + " : " + d.path("condition").asText()));
            }
            liens.add(new DependencyDesign(de, vers, condition));
        }
        List<TriggerDesign> declencheurs = instantane.has("triggers")
                ? reconstruireDeclencheurs(chain, instantane.get("triggers"), numeroSource, problemes) : null;
        List<VariableDesign> variables = instantane.has("variables")
                ? reconstruireVariables(chain, instantane.get("variables"), secretValues, problemes, avertissements)
                : null;
        AlertRuleDesign alerte = instantane.has("alertRule")
                ? reconstruireAlerte(chain, instantane.get("alertRule"), avertissements) : null;

        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        return new DesignRequest(versionAttendue, null, etapes, liens, declencheurs, variables, alerte);
    }

    // ---- Jobs ----

    /**
     * Ressources du job dans l'instantané, retrouvées par NOM dans l'environnement de la chaîne. Instantané antérieur
     * (pas de clé {@code ressources}) : {@code null}, ressources du job inchangées. Ressource disparue : problème signalé.
     */
    private List<com.homelab.app.web.JobController.RessourceJob> ressourcesDeLInstantane(Chain chain, String ref, JsonNode j,
                                                                                         long numeroSource, List<Problem> problemes) {
        if (!j.has("ressources") || !j.get("ressources").isArray()) {
            return null;
        }
        List<com.homelab.app.web.JobController.RessourceJob> voulues = new ArrayList<>();
        for (JsonNode r : j.get("ressources")) {
            String nom = r.path("ressource").asText(null);
            com.homelab.app.domain.Ressource trouvee = liensRessources.parNom(chain.getEnvironmentId(), nom);
            if (trouvee == null) {
                problemes.add(new Problem(ref, "job.ressources", "La ressource « " + nom + " » du job « "
                        + j.path("name").asText() + " » (version " + numeroSource
                        + ") n'existe plus dans l'environnement : la recréer avant de rétablir cette version"));
                continue;
            }
            voulues.add(new com.homelab.app.web.JobController.RessourceJob(trouvee.getId(),
                    r.hasNonNull("quantite") ? r.get("quantite").asInt() : 1));
        }
        return voulues;
    }

    private JobDesign reconstruireJob(Chain chain, String ref, long jobId, Map<Long, JsonNode> jobsInstantane,
                                      JobsPartages politique, long numeroSource, List<Problem> problemes,
                                      List<String> avertissements, Set<Long> jobsSignales) {
        JsonNode j = jobsInstantane.get(jobId);
        if (j == null) {
            problemes.add(new Problem(ref, "job", "La version " + numeroSource + " ne décrit pas le job " + jobId));
            return null;
        }
        JobType type = valeur(JobType.class, j.path("type").asText(null));
        if (type == null) {
            problemes.add(new Problem(ref, "job.type", "Type de job inconnu dans la version " + numeroSource
                    + " : " + j.path("type").asText()));
            return null;
        }
        Long agentId = null;
        if (type == JobType.AGENT) {
            // l'instantané porte le NOM de l'agent : il est retrouvé par son nom (l'id peut avoir été supprimé)
            String nomAgent = j.hasNonNull("agent") ? j.get("agent").asText() : null;
            Agent agent = nomAgent == null ? null : agentRepository.findByNom(nomAgent).orElse(null);
            if (agent == null) {
                problemes.add(new Problem(ref, "job.agentId", nomAgent == null
                        ? "La version " + numeroSource + " ne désigne aucun agent pour le job « "
                                + j.path("name").asText() + " »"
                        : "L'agent « " + nomAgent + " » du job « " + j.path("name").asText() + " » (version "
                                + numeroSource + ") n'existe plus : le recréer avant de rétablir cette version"));
                return null;
            }
            agentId = agent.getId();
        }
        Job courant = jobRepository.findById(jobId).orElse(null);
        Long application = courant == null ? chain.getApplication().getId() : courant.getApplication().getId();
        // description et enabled ne sont pas dans l'instantané : valeurs actuelles gardées (job recréé : défauts)
        JobRequest champs = new JobRequest(application, j.path("name").asText(), courant == null ? null
                : courant.getDescription(), type, j.hasNonNull("taskPayload") ? j.get("taskPayload").asText() : null,
                entier(j, "timeoutSeconds"), entier(j, "retryCount"), entier(j, "retryDelaySeconds"), null, agentId,
                // instantanés antérieurs à V18 : pas de champ, donc comportement historique (vrai)
                j.hasNonNull("propagerErreur") ? j.get("propagerErreur").asBoolean() : Boolean.TRUE,
                j.hasNonNull("priorite") ? j.get("priorite").asInt() : null,
                ressourcesDeLInstantane(chain, ref, j, numeroSource, problemes),
                // instantanés antérieurs à V27 : pas de champ ; vide = effacer (l'instantané est l'état voulu)
                j.hasNonNull("sorties") ? j.get("sorties").asText() : "");
        signalerConnexionAbsente(chain.getEnvironment().getId(), jobId, champs, jobsSignales, avertissements);
        if (courant == null) {
            return new JobDesign(null, champs, null, null);
        }
        if (!champs.differeDe(courant)) {
            return new JobDesign(jobId, null, null, null);
        }
        List<Long> autres = stepRepository.findChainIdsUsingJob(jobId).stream()
                .filter(id -> !id.equals(chain.getId())).toList();
        if (autres.isEmpty()) {
            return new JobDesign(jobId, champs, null, null);
        }
        return switch (politique) {
            case MODIFY -> new JobDesign(jobId, champs, true, null);
            case DUPLICATE -> new JobDesign(jobId, champs, null, true);
            case REFUSE -> {
                String noms = chainRepository.findAllById(autres).stream()
                        .map(c -> "« " + c.getName() + " » (id " + c.getId() + ")").sorted()
                        .collect(Collectors.joining(", "));
                problemes.add(new Problem(ref, "job.sharedJobs", "Le job « " + courant.getName() + " » (id " + jobId
                        + ") a été modifié depuis la version " + numeroSource + " et est utilisé par d'autres chaînes : "
                        + noms + " ; choisir sharedJobs = MODIFY (rétablir pour toutes les chaînes) ou DUPLICATE"
                        + " (une copie rétablie pour cette étape)"));
                yield null;
            }
        };
    }

    /** Job SQL_SCRIPT ou SSH dont la connexion nommée dans le payload n'existe pas (le moteur la résout au lancement). */
    private void signalerConnexionAbsente(Long environnement, long jobId, JobRequest champs, Set<Long> signales,
                                          List<String> avertissements) {
        if ((champs.type() != JobType.SQL_SCRIPT && champs.type() != JobType.SSH) || champs.taskPayload() == null
                || !signales.add(jobId)) {
            return;
        }
        try {
            JsonNode payload = json.readTree(champs.taskPayload());
            String nom = payload.path("connexion").asText("");
            if (!nom.isBlank() && !connexionRepository.existsByEnvironment_IdAndName(environnement, nom)) {
                avertissements.add("Le job « " + champs.name() + " » référence la connexion « " + nom
                        + " », qui n'existe pas dans l'environnement : à (re)créer avant la prochaine exécution");
            }
        } catch (Exception e) {
            // payload illisible : rien à signaler ici, le moteur le refusera à l'exécution
        }
    }

    // ---- Déclencheurs ----

    private List<TriggerDesign> reconstruireDeclencheurs(Chain chain, JsonNode triggers, long numeroSource,
                                                         List<Problem> problemes) {
        Set<Long> presents = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).stream()
                .map(JobTrigger::getId).collect(Collectors.toSet());
        List<TriggerDesign> resultat = new ArrayList<>();
        int i = 0;
        for (JsonNode t : triggers) {
            String ref = ValidateurDesSections.REF_DECLENCHEUR + i++;
            ScheduleType type = valeur(ScheduleType.class, t.path("scheduleType").asText(null));
            if (type == null) {
                problemes.add(new Problem(ref, "scheduleType", "Type de planification inconnu dans la version "
                        + numeroSource + " : " + t.path("scheduleType").asText()));
                continue;
            }
            CatchUpPolicy rattrapage = t.hasNonNull("catchUpPolicy")
                    ? valeur(CatchUpPolicy.class, t.get("catchUpPolicy").asText()) : null;
            if (t.hasNonNull("catchUpPolicy") && rattrapage == null) {
                problemes.add(new Problem(ref, "catchUpPolicy", "Politique de rattrapage inconnue dans la version "
                        + numeroSource + " : " + t.get("catchUpPolicy").asText()));
                continue;
            }
            TriggerRequest champs = new TriggerRequest(chain.getId(), longue(t, "calendarId"),
                    entier(t, "productionDateOffset"), type, t.path("cronExpression").asText(null),
                    entier(t, "cycleSeconds"), heure(t, "windowStartTime"), heure(t, "windowEndTime"), rattrapage,
                    t.hasNonNull("enabled") ? t.get("enabled").asBoolean() : null, t.path("webhookMapping").asText(null));
            long id = t.path("id").asLong();
            resultat.add(new TriggerDesign(presents.contains(id) ? id : null, champs));
        }
        return resultat;
    }

    // ---- Variables ----

    private List<VariableDesign> reconstruireVariables(Chain chain, JsonNode variables, Map<String, String> fournies,
                                                       List<Problem> problemes, List<String> avertissements) {
        List<Variable> courantes = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId());
        Map<Long, Variable> parId = courantes.stream().collect(Collectors.toMap(Variable::getId, Function.identity()));
        Map<String, Variable> parNom = courantes.stream().collect(Collectors.toMap(Variable::getName, Function.identity()));
        // appariement : par id d'abord, puis par nom parmi les variables encore libres (une variable actuelle
        // ne sert qu'une fois : le validateur refuse un id désigné deux fois)
        List<JsonNode> voulues = new ArrayList<>();
        variables.forEach(voulues::add);
        Variable[] cibles = new Variable[voulues.size()];
        Set<Long> prises = new HashSet<>();
        for (int i = 0; i < voulues.size(); i++) {
            Variable v = parId.get(voulues.get(i).path("id").asLong());
            if (v != null && prises.add(v.getId())) {
                cibles[i] = v;
            }
        }
        for (int i = 0; i < voulues.size(); i++) {
            if (cibles[i] == null) {
                Variable v = parNom.get(voulues.get(i).path("name").asText());
                if (v != null && prises.add(v.getId())) {
                    cibles[i] = v;
                }
            }
        }
        Map<String, String> valeurs = fournies == null ? Map.of() : fournies;
        Set<String> secretsDeLaVersion = new HashSet<>();
        List<VariableDesign> resultat = new ArrayList<>();
        for (int i = 0; i < voulues.size(); i++) {
            JsonNode v = voulues.get(i);
            String nom = v.path("name").asText();
            boolean secret = v.path("secret").asBoolean();
            Variable cible = cibles[i];
            Long id = cible == null ? null : cible.getId();
            String valeur;
            if (!secret) {
                valeur = v.hasNonNull("value") ? v.get("value").asText() : "";
            } else {
                secretsDeLaVersion.add(nom);
                if (valeurs.containsKey(nom)) {
                    valeur = valeurs.get(nom);
                } else if (cible != null) {
                    // valeur absente de l'instantané : on garde l'actuelle (jamais d'invention)
                    valeur = cible.isSecret() ? null : cible.getValue();
                } else {
                    problemes.add(new Problem(ValidateurDesSections.REF_VARIABLE + i, "value", "La variable secrète « "
                            + nom + " » n'existe plus et sa valeur n'est pas dans la version : la fournir dans"
                            + " secretValues"));
                    continue;
                }
            }
            resultat.add(new VariableDesign(id, nom, valeur, secret));
        }
        valeurs.keySet().stream().sorted().filter(n -> !secretsDeLaVersion.contains(n)).forEach(n ->
                avertissements.add("secretValues : « " + n + " » ignorée (la version n'a pas de variable secrète"
                        + " de ce nom)"));
        return resultat;
    }

    // ---- Règle d'alerte ----

    private AlertRuleDesign reconstruireAlerte(Chain chain, JsonNode regle, List<String> avertissements) {
        Optional<AlertRule> courante = alertRuleRepository.findById(chain.getId());
        String webhookActuel = courante.map(AlertRule::getWebhookUrl).orElse(null);
        if (regle.isNull()) {
            boolean active = courante.isPresent() && (courante.get().isOnFailure() || courante.get().isOnOverrun()
                    || courante.get().getOverrunFactor().compareTo(AlertRule.FACTEUR_PAR_DEFAUT) != 0);
            if (!active) {
                return null;
            }
            avertissements.add("La version n'avait pas de règle d'alerte : la règle actuelle est neutralisée"
                    + " (alerte sur échec et sur dépassement désactivées), pas supprimée");
            return new AlertRuleDesign(false, false, AlertRule.FACTEUR_PAR_DEFAUT, webhookActuel);
        }
        boolean webhookDeLaVersion = regle.path("webhookConfigured").asBoolean();
        if (webhookDeLaVersion != (webhookActuel != null)) {
            avertissements.add("Le webhook d'alerte n'est jamais modifié par un retour arrière : la version "
                    + (webhookDeLaVersion ? "avait un webhook propre, la chaîne n'en a plus"
                    : "n'avait pas de webhook propre, la chaîne en a un") + " (webhook actuel conservé)");
        }
        BigDecimal facteur = regle.hasNonNull("overrunFactor") ? regle.get("overrunFactor").decimalValue() : null;
        return new AlertRuleDesign(regle.path("onFailure").asBoolean(), regle.path("onOverrun").asBoolean(), facteur,
                webhookActuel);
    }

    // ---- Lecture JSON ----

    private static <E extends Enum<E>> E valeur(Class<E> type, String texte) {
        if (texte == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, texte);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer entier(JsonNode n, String champ) {
        return n.hasNonNull(champ) ? n.get(champ).asInt() : null;
    }

    private static Long longue(JsonNode n, String champ) {
        return n.hasNonNull(champ) ? n.get(champ).asLong() : null;
    }

    private static LocalTime heure(JsonNode n, String champ) {
        return n.hasNonNull(champ) ? LocalTime.parse(n.get(champ).asText()) : null;
    }
}
