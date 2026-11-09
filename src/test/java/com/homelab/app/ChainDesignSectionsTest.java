package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.VariableRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sections déclencheurs, variables et règle d'alerte de la publication ({@code PUT /chains/{id}/design}) :
 * section présente = état voulu complet, section absente = inchangée ; validation de toutes les sections
 * avant la première écriture ; instantané et audit sans valeur de secret ni URL de webhook.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChainDesignSectionsTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired AlertRuleRepository alertRuleRepository;

    @Test
    void publieUnDeclencheurCron() throws Exception {
        Chain chain = chaine(application("DSEC-CRON"), "cron");

        Map<String, Object> corps = corps(0);
        corps.put("steps", List.of());
        corps.put("dependencies", List.of());
        corps.put("triggers", List.of(declencheur(null, cron(chain, "0 0 2 * * *"))));
        JsonNode reponse = lire(publier(chain, corps)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andReturn().getResponse().getContentAsString());

        List<JobTrigger> triggers = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId());
        assertThat(triggers).hasSize(1);
        JobTrigger t = triggers.get(0);
        assertThat(t.getScheduleType()).isEqualTo(ScheduleType.CRON);
        assertThat(t.getCronExpression()).isEqualTo("0 0 2 * * *");
        assertThat(t.getLastFiredAt()).isNull();
        assertThat(reponse.get("triggerIds")).hasSize(1);
        assertThat(reponse.at("/triggerIds/0").asLong()).isEqualTo(t.getId());
        // la publication ne déclenche rien
        assertThat(productionRepository.findByChainIdAndStatusIn(chain.getId(), List.of(ProductionStatus.values())))
                .isEmpty();
        assertThat(changements(chain)).containsExactly("déclencheur ajouté : CRON « 0 0 2 * * * »");
    }

    @Test
    void declencheurAutreChaineRefuse400() throws Exception {
        Application app = application("DSEC-AUTRE");
        Chain chain = chaine(app, "cible");
        Chain autre = chaine(app, "autre");
        JobTrigger etranger = triggerExistant(autre, ScheduleType.CYCLIC, null, 60);

        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of(
                declencheur(null, cron(autre, "0 0 2 * * *")),
                declencheur(etranger.getId(), cron(chain, "0 0 3 * * *"))));
        publier(chain, corps)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("trigger:0"))
                .andExpect(jsonPath("$.problems[0].field").value("targetId"))
                .andExpect(jsonPath("$.problems[1].ref").value("trigger:1"))
                .andExpect(jsonPath("$.problems[1].field").value("id"));

        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).isEmpty();
        JobTrigger relu = triggerRepository.findById(etranger.getId()).orElseThrow();
        assertThat(relu.getScheduleType()).isEqualTo(ScheduleType.CYCLIC);
        assertThat(relu.getTargetId()).isEqualTo(autre.getId());
        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
        assertThat(audits(chain)).isEmpty();
    }

    @Test
    void variableSecreteConserveeSansValeur() throws Exception {
        Chain chain = chaine(application("DSEC-SECRET"), "secret");
        Variable token = variable(chain, "TOKEN", "S3CRET", true);

        // valeur absente : inchangée
        Map<String, Object> corps = corps(0);
        corps.put("variables", List.of(var(token.getId(), "TOKEN", null, true)));
        publier(chain, corps).andExpect(status().isOk());
        assertThat(variableRepository.findById(token.getId()).orElseThrow().getValue()).isEqualTo("S3CRET");

        // masque « *** » renvoyé par la lecture : inchangée aussi (même convention que l'écran Variables)
        corps = corps(1);
        corps.put("variables", List.of(var(token.getId(), "TOKEN", "***", true)));
        publier(chain, corps).andExpect(status().isOk());
        Variable relue = variableRepository.findById(token.getId()).orElseThrow();
        assertThat(relue.getValue()).isEqualTo("S3CRET");
        assertThat(relue.isSecret()).isTrue();

        // nouvelle valeur : remplacée, libellé sans la valeur
        corps = corps(2);
        corps.put("variables", List.of(var(token.getId(), "TOKEN", "NOUVEAU-S3CRET", true)));
        publier(chain, corps).andExpect(status().isOk());
        assertThat(variableRepository.findById(token.getId()).orElseThrow().getValue()).isEqualTo("NOUVEAU-S3CRET");
        List<AuditLog> logs = audits(chain);
        assertThat(logs).hasSize(3);
        assertThat(logs).allSatisfy(l -> assertThat(l.getDetails()).doesNotContain("S3CRET"));
        assertThat(textes(lire(logs.get(0).getDetails()).get("changes"))).isEmpty();
        assertThat(textes(lire(logs.get(1).getDetails()).get("changes"))).isEmpty();
        assertThat(textes(lire(logs.get(2).getDetails()).get("changes")))
                .containsExactly("variable modifiée : TOKEN (valeur modifiée)");

        // retirer le secret sans fournir de valeur : refusé
        corps = corps(3);
        corps.put("variables", List.of(var(token.getId(), "TOKEN", null, false)));
        publier(chain, corps)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("variable:0"))
                .andExpect(jsonPath("$.problems[0].field").value("value"));
    }

    @Test
    void nomDeVariableReserveRefuse400() throws Exception {
        Chain chain = chaine(application("DSEC-PATH"), "path");

        Map<String, Object> corps = corps(0);
        corps.put("variables", List.of(var(null, "OK_NOM", "1", false), var(null, "PATH", "/tmp", false),
                var(null, "minuscule", "x", false)));
        publier(chain, corps)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(2))
                .andExpect(jsonPath("$.problems[0].ref").value("variable:1"))
                .andExpect(jsonPath("$.problems[0].field").value("name"))
                .andExpect(jsonPath("$.problems[0].message").value("Nom de variable réservé : PATH"))
                .andExpect(jsonPath("$.problems[1].ref").value("variable:2"));

        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())).isEmpty();
    }

    @Test
    void regleDAlerteAppliquee() throws Exception {
        Chain chain = chaine(application("DSEC-ALERTE"), "alerte");

        Map<String, Object> mauvaise = corps(0);
        mauvaise.put("alertRule", alerte(true, true, "0.5", "ftp://hooks.exemple/x"));
        publier(chain, mauvaise)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("alertRule"))
                .andExpect(jsonPath("$.problems[0].field").value("overrunFactor"))
                .andExpect(jsonPath("$.problems[1].ref").value("alertRule"))
                .andExpect(jsonPath("$.problems[1].field").value("webhookUrl"));
        assertThat(alertRuleRepository.findById(chain.getId())).isEmpty();

        Map<String, Object> corps = corps(0);
        corps.put("alertRule", alerte(true, true, "3", "https://hooks.exemple/XYZ"));
        publier(chain, corps).andExpect(status().isOk());

        AlertRule regle = alertRuleRepository.findById(chain.getId()).orElseThrow();
        assertThat(regle.isOnFailure()).isTrue();
        assertThat(regle.isOnOverrun()).isTrue();
        assertThat(regle.getOverrunFactor()).isEqualByComparingTo("3.0");
        assertThat(regle.getWebhookUrl()).isEqualTo("https://hooks.exemple/XYZ");
        assertThat(changements(chain)).containsExactly("règle d'alerte : onFailure false → true, onOverrun false → true,"
                + " overrunFactor 2.0 → 3.0, webhookUrl modifiée");
    }

    @Test
    void instantaneContientLesSectionsSansSecret() throws Exception {
        Chain chain = chaine(application("DSEC-INST"), "inst");

        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of(declencheur(null, cron(chain, "0 30 1 * * *"))));
        corps.put("variables", List.of(var(null, "TOKEN", "SECRET-XYZ", true), var(null, "REGION", "eu", false)));
        corps.put("alertRule", alerte(false, true, "2.5", "https://hooks.exemple/SECRETHOOK"));
        publier(chain, corps).andExpect(status().isOk());

        ChainVersion version = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0);
        String brut = version.getSnapshot();
        assertThat(brut).doesNotContain("SECRET-XYZ").doesNotContain("SECRETHOOK").doesNotContain("hooks.exemple");
        JsonNode inst = lire(brut);
        JobTrigger t = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).get(0);
        assertThat(inst.get("triggers")).hasSize(1);
        assertThat(inst.at("/triggers/0/id").asLong()).isEqualTo(t.getId());
        assertThat(inst.at("/triggers/0/scheduleType").asText()).isEqualTo("CRON");
        assertThat(inst.at("/triggers/0/cronExpression").asText()).isEqualTo("0 30 1 * * *");
        assertThat(inst.at("/triggers/0/catchUpPolicy").asText()).isEqualTo("NONE");
        assertThat(inst.at("/triggers/0/productionDateOffset").asInt()).isEqualTo(-1);
        assertThat(inst.at("/triggers/0/enabled").asBoolean()).isTrue();
        assertThat(inst.get("variables")).hasSize(2);
        assertThat(inst.at("/variables/0/name").asText()).isEqualTo("REGION");
        assertThat(inst.at("/variables/0/secret").asBoolean()).isFalse();
        assertThat(inst.at("/variables/0/value").asText()).isEqualTo("eu");
        assertThat(inst.at("/variables/1/name").asText()).isEqualTo("TOKEN");
        assertThat(inst.at("/variables/1/secret").asBoolean()).isTrue();
        assertThat(inst.at("/variables/1").has("value")).isFalse();
        assertThat(inst.at("/alertRule/onFailure").asBoolean()).isFalse();
        assertThat(inst.at("/alertRule/onOverrun").asBoolean()).isTrue();
        assertThat(inst.at("/alertRule/overrunFactor").decimalValue()).isEqualByComparingTo("2.5");
        assertThat(inst.at("/alertRule/webhookConfigured").asBoolean()).isTrue();
        assertThat(inst.at("/alertRule").has("webhookUrl")).isFalse();

        String details = auditUnique(chain).getDetails();
        assertThat(details).doesNotContain("SECRET-XYZ").doesNotContain("SECRETHOOK").doesNotContain("hooks.exemple");
        assertThat(textes(lire(details).get("changes"))).containsExactly(
                "déclencheur ajouté : CRON « 0 30 1 * * * »",
                "variable ajoutée : TOKEN",
                "variable ajoutée : REGION",
                "règle d'alerte : onOverrun false → true, overrunFactor 2.0 → 2.5, webhookUrl modifiée");
    }

    @Test
    void auditFiltreParCible() throws Exception {
        Application app = application("DSEC-FILTRE");
        Chain chain = chaine(app, "filtre");
        Chain autre = chaine(app, "filtre-autre");
        publier(chain, corps(0)).andExpect(status().isOk());
        publier(chain, corps(1)).andExpect(status().isOk());
        publier(autre, corps(0)).andExpect(status().isOk());
        // préfixe commun : « chain 1 » ne doit pas trouver « chain 12 »
        auditLogRepository.save(new AuditLog("PUBLISH_CHAIN_DESIGN", "chain " + chain.getId() + "0", "x", "{}"));

        mvc.perform(get("/api/v1/audit").param("page", "0").param("size", "50")
                        .param("target", "chain " + chain.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].target").value("chain " + chain.getId()))
                .andExpect(jsonPath("$.items[1].target").value("chain " + chain.getId()));
        mvc.perform(get("/api/audit").param("page", "0").param("target", "chain " + chain.getId())
                        .param("action", "UPDATE_ALERT_RULE"))
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/audit").param("page", "0").param("target", "chain " + autre.getId())
                        .param("action", "PUBLISH_CHAIN_DESIGN"))
                .andExpect(jsonPath("$.total").value(1));
        // sans pagination (ancien format) : le filtre s'applique aussi
        mvc.perform(get("/api/v1/audit").param("target", "chain " + autre.getId()))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void sectionAbsenteInchangee() throws Exception {
        Chain chain = chaine(application("DSEC-ABSENTE"), "absente");
        Variable v = variable(chain, "GARDEE", "1", false);

        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of(declencheur(null, cron(chain, "0 0 4 * * *"))));
        publier(chain, corps).andExpect(status().isOk());

        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()))
                .extracting(Variable::getId).containsExactly(v.getId());
        assertThat(variableRepository.findById(v.getId()).orElseThrow().getValue()).isEqualTo("1");
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).hasSize(1);
    }

    @Test
    void sectionPresenteVideSupprimeTout() throws Exception {
        Application app = application("DSEC-VIDE");
        Chain chain = chaine(app, "vide");
        Chain autre = chaine(app, "vide-autre");
        JobTrigger t = triggerExistant(chain, ScheduleType.CRON, "0 0 1 * * *", null);
        JobTrigger tAutre = triggerExistant(autre, ScheduleType.CRON, "0 0 1 * * *", null);
        variable(chain, "A", "1", false);
        variable(chain, "B", "2", true);
        Variable vAutre = variable(autre, "A", "1", false);
        Variable vApp = new Variable();
        vApp.setScope(VariableScope.APPLICATION);
        vApp.setScopeId(app.getId());
        vApp.setName("A");
        vApp.setValue("app");
        vApp = variableRepository.save(vApp);

        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of());
        corps.put("variables", List.of());
        publier(chain, corps).andExpect(status().isOk());

        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).isEmpty();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())).isEmpty();
        assertThat(triggerRepository.findById(tAutre.getId())).isPresent();
        assertThat(variableRepository.findById(vAutre.getId())).isPresent();
        assertThat(variableRepository.findById(vApp.getId())).isPresent();
        assertThat(changements(chain)).containsExactly(
                "déclencheur supprimé : #" + t.getId(),
                "variable supprimée : A",
                "variable supprimée : B");
    }

    @Test
    void unePublicationSeuleDesSectionsNeToucheNiEtapesNiLiens() throws Exception {
        Application app = application("DSEC-SEULES");
        Job job = job(app, "j");
        Chain chain = chaine(app, "seules");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a);

        // ni « steps » ni « dependencies » : étapes et liens inchangés
        Map<String, Object> corps = corps(0);
        corps.put("variables", List.of(var(null, "NOUVELLE", "x", false)));
        publier(chain, corps)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.steps.length()").value(0))
                .andExpect(jsonPath("$.variableIds.length()").value(1));
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()))
                .extracting(ChainStep::getName).containsExactlyInAnyOrder("A", "B");
        assertThat(dependencyRepository.findActiveByChainId(chain.getId())).hasSize(1);
        assertThat(changements(chain)).containsExactly("variable ajoutée : NOUVELLE");
        // l'instantané garde les étapes et liens existants
        JsonNode inst = lire(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0).getSnapshot());
        assertThat(inst.get("steps")).hasSize(2);
        assertThat(inst.get("dependencies")).hasSize(1);

        // sans aucune section ni liste : comportement E0 inchangé (listes absentes = vides)
        publier(chain, corps(1)).andExpect(status().isOk());
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()))
                .extracting(Variable::getName).containsExactly("NOUVELLE");
    }

    @Test
    void erreursDeToutesLesSectionsDansUneSeuleReponse400() throws Exception {
        Application app = application("DSEC-TOUTES");
        Job job = job(app, "j");
        Chain chain = chaine(app, "toutes");

        Map<String, Object> corps = corps(0);
        corps.put("steps", List.of(etape("a", "A", job), etape("a", "B", job)));
        corps.put("dependencies", List.of());
        Map<String, Object> sansCron = cron(chain, null);
        Map<String, Object> mauvaisCron = cron(chain, "pas un cron");
        corps.put("triggers", List.of(declencheur(null, sansCron), declencheur(null, mauvaisCron)));
        corps.put("variables", List.of(var(null, "HOME", "x", false), var(null, "SANS_VALEUR", null, false)));
        corps.put("alertRule", alerte(true, false, null, "pas une url"));

        JsonNode reponse = lire(publier(chain, corps)
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString());
        List<String> refsChamps = new ArrayList<>();
        reponse.get("problems").forEach(p -> refsChamps.add(p.get("ref").asText() + "/" + p.get("field").asText()));
        assertThat(refsChamps).containsExactly(
                "a/ref",
                "trigger:0/cronExpression",
                "trigger:1/cronExpression",
                "variable:0/name",
                "variable:1/value",
                "alertRule/webhookUrl");

        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).isEmpty();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())).isEmpty();
        assertThat(alertRuleRepository.findById(chain.getId())).isEmpty();
        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).isEmpty();
        assertThat(audits(chain)).isEmpty();
    }

    @Test
    void renommageCroiseDeVariablesRefuse() throws Exception {
        Chain chain = chaine(application("DSEC-CROISE"), "croise");
        Variable a = variable(chain, "A", "1", false);
        Variable b = variable(chain, "B", "2", false);

        Map<String, Object> croise = corps(0);
        croise.put("variables", List.of(var(a.getId(), "B", "1", false), var(b.getId(), "A", "2", false)));
        publier(chain, croise)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("variable:0"))
                .andExpect(jsonPath("$.problems[0].field").value("name"))
                .andExpect(jsonPath("$.problems[1].ref").value("variable:1"));

        // deux variables du même nom dans l'état voulu : refusé aussi
        Map<String, Object> doublon = corps(0);
        doublon.put("variables", List.of(var(a.getId(), "A", "1", false), var(null, "A", "3", false)));
        publier(chain, doublon)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("variable:1"))
                .andExpect(jsonPath("$.problems[0].field").value("name"));

        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()))
                .extracting(Variable::getName, Variable::getValue)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("A", "1"),
                        org.assertj.core.groups.Tuple.tuple("B", "2"));

        // renommer sur le nom d'une variable supprimée dans la même publication : accepté
        Map<String, Object> remplace = corps(0);
        remplace.put("variables", List.of(var(a.getId(), "B", "1", false)));
        publier(chain, remplace).andExpect(status().isOk());
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()))
                .extracting(Variable::getId, Variable::getName)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(a.getId(), "B"));
        assertThat(changements(chain)).containsExactly(
                "variable supprimée : B",
                "variable modifiée : A (name A → B)");
    }

    @Test
    void lastFiredAtConserve() throws Exception {
        Chain chain = chaine(application("DSEC-LAST"), "last");
        JobTrigger t = triggerExistant(chain, ScheduleType.CYCLIC, null, 60);
        Instant dernier = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);
        t.setLastFiredAt(dernier);
        triggerRepository.save(t);

        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("targetId", chain.getId());
        champs.put("scheduleType", "CYCLIC");
        champs.put("cycleSeconds", 120);
        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of(declencheur(t.getId(), champs)));
        publier(chain, corps)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.triggerIds[0]").value(t.getId()));

        JobTrigger relu = triggerRepository.findById(t.getId()).orElseThrow();
        assertThat(relu.getCycleSeconds()).isEqualTo(120);
        assertThat(relu.getLastFiredAt()).isEqualTo(dernier);
        assertThat(productionRepository.findByChainIdAndStatusIn(chain.getId(), List.of(ProductionStatus.values())))
                .isEmpty();
        assertThat(changements(chain)).containsExactly("déclencheur modifié : #" + t.getId() + " (cycleSeconds 60 → 120)");
    }

    @Test
    void productionEnCoursRefuseLesSectionsAussi() throws Exception {
        Chain chain = chaine(application("DSEC-409"), "encours");
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        productionRepository.save(prod);

        Map<String, Object> corps = corps(0);
        corps.put("triggers", List.of(declencheur(null, cron(chain, "0 0 2 * * *"))));
        corps.put("alertRule", alerte(true, false, null, null));
        publier(chain, corps).andExpect(status().isConflict());

        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).isEmpty();
        assertThat(alertRuleRepository.findById(chain.getId())).isEmpty();
        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
    }

    @Test
    void variableNonSecreteModifieeMontreLesValeurs() throws Exception {
        Chain chain = chaine(application("DSEC-VALEUR"), "valeur");
        Variable v = variable(chain, "REGION", "eu", false);

        Map<String, Object> corps = corps(0);
        corps.put("variables", List.of(var(v.getId(), "REGION", "us", false)));
        publier(chain, corps)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.variableIds[0]").value(v.getId()));
        assertThat(changements(chain)).containsExactly("variable modifiée : REGION (valeur eu → us)");
    }

    @Test
    void refsDEtapesReserveesAuxSectionsRefusees() throws Exception {
        Application app = application("DSEC-REFS");
        Job job = job(app, "j");
        Chain chain = chaine(app, "refs");

        Map<String, Object> corps = corps(0);
        corps.put("steps", List.of(etape("trigger:0", "A", job), etape("variable:3", "B", job),
                etape("alertRule", "C", job), etape("triggerA", "D", job)));
        corps.put("dependencies", List.of());
        publier(chain, corps)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(3))
                .andExpect(jsonPath("$.problems[0].ref").value("trigger:0"))
                .andExpect(jsonPath("$.problems[0].field").value("ref"))
                .andExpect(jsonPath("$.problems[1].ref").value("variable:3"))
                .andExpect(jsonPath("$.problems[2].ref").value("alertRule"));
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
    }

    // ---- Outils ----

    private Map<String, Object> corps(long version) {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        return corps;
    }

    private ResultActions publier(Chain chain, Map<String, Object> corps) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    private static Map<String, Object> declencheur(Long id, Map<String, Object> champs) {
        Map<String, Object> d = new HashMap<>();
        d.put("id", id);
        d.put("fields", champs);
        return d;
    }

    private static Map<String, Object> cron(Chain chain, String expression) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("targetId", chain.getId());
        f.put("scheduleType", "CRON");
        f.put("cronExpression", expression);
        return f;
    }

    private static Map<String, Object> var(Long id, String nom, String valeur, boolean secret) {
        Map<String, Object> v = new HashMap<>();
        v.put("id", id);
        v.put("name", nom);
        v.put("value", valeur);
        v.put("secret", secret);
        return v;
    }

    private static Map<String, Object> alerte(boolean echec, boolean depassement, String facteur, String webhook) {
        Map<String, Object> a = new HashMap<>();
        a.put("onFailure", echec);
        a.put("onOverrun", depassement);
        a.put("overrunFactor", facteur == null ? null : new BigDecimal(facteur));
        a.put("webhookUrl", webhook);
        return a;
    }

    private static Map<String, Object> etape(String ref, String nom, Job job) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        e.put("name", nom);
        e.put("job", Map.of("id", job.getId()));
        return e;
    }

    private JsonNode lire(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> textes(JsonNode tableau) {
        List<String> textes = new ArrayList<>();
        tableau.forEach(n -> textes.add(n.asText()));
        return textes;
    }

    /** Entrées d'audit de la chaîne, par id croissant. */
    private List<AuditLog> audits(Chain chain) {
        return auditLogRepository.findAll().stream()
                .filter(l -> ("chain " + chain.getId()).equals(l.getTarget()))
                .sorted(java.util.Comparator.comparing(AuditLog::getId))
                .toList();
    }

    private AuditLog auditUnique(Chain chain) {
        List<AuditLog> logs = audits(chain);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getAction()).isEqualTo("PUBLISH_CHAIN_DESIGN");
        return logs.get(0);
    }

    /** Changements de la dernière publication de la chaîne. */
    private List<String> changements(Chain chain) {
        List<AuditLog> logs = audits(chain);
        return textes(lire(logs.get(logs.size() - 1).getDetails()).get("changes"));
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Chain chaine(Application app, String nom) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(nom);
        return chainRepository.save(chain);
    }

    private Job job(Application app, String nom) {
        Job job = new Job();
        job.setApplication(app);
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        return stepRepository.save(step);
    }

    private void dependance(ChainStep step, ChainStep prerequis) {
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(prerequis);
        dep.setCondition(DependencyCondition.ON_SUCCESS);
        dependencyRepository.save(dep);
    }

    private JobTrigger triggerExistant(Chain chain, ScheduleType type, String cron, Integer cycle) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(chain.getId());
        t.setScheduleType(type);
        t.setCronExpression(cron);
        t.setCycleSeconds(cycle);
        return triggerRepository.save(t);
    }

    private Variable variable(Chain chain, String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(chain.getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        return variableRepository.save(v);
    }
}
