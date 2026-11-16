package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.repository.ChainProposalRepository;
import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Export/import YAML et promotion d'une chaîne d'un environnement à l'autre (lot L2g). */
@SpringBootTest
@AutoConfigureMockMvc
class PortabiliteTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired AuditLogRepository auditRepository;
    @Autowired ChainProposalRepository propositionRepository;
    @Autowired SchedulerProperties proprietes;

    /** Le profil de test publie en direct ; chaque test qui bascule en « proposition obligatoire » le rétablit. */
    @AfterEach
    void retablirPublicationDirecte() {
        proprietes.getPublication().setPropositionObligatoire(false);
    }

    // ---- outils ----

    private String suffixe() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    private long environnement(String code) throws Exception {
        return lire(mvc.perform(post("/api/v1/environments").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("code", code))))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString()).get("id").asLong();
    }

    private long chaine(long envId, String nom) throws Exception {
        return lire(mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("name", nom, "environmentId", envId))))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString()).get("id").asLong();
    }

    private JsonNode lire(String s) throws Exception {
        return json.readTree(s);
    }

    private Map<String, Object> job(String nom, String payload) {
        return Map.of("fields", Map.of("name", nom, "type", "SHELL", "taskPayload", payload));
    }

    /** Conception de départ : deux étapes liées, un déclencheur CRON, une variable claire, un secret, une alerte avec webhook. */
    private void concevoir(long chainId) throws Exception {
        Map<String, Object> corps = new java.util.LinkedHashMap<>();
        corps.put("version", 0);
        corps.put("steps", List.of(
                Map.of("ref", "a", "name", "extraire", "job", job("job-extraire", "echo extraire"), "x", 10.0, "y", 20.0),
                Map.of("ref", "b", "name", "charger", "job", job("job-charger", "echo charger"))));
        corps.put("dependencies", List.of(Map.of("fromRef", "a", "toRef", "b", "condition", "ON_SUCCESS")));
        corps.put("triggers", List.of(Map.of("fields", Map.of("targetId", chainId, "scheduleType", "CRON",
                "cronExpression", "0 0 2 * * *", "catchUpPolicy", "NONE", "enabled", true))));
        corps.put("variables", List.of(
                Map.of("name", "REGION", "value", "eu", "secret", false),
                Map.of("name", "TOKEN", "value", "S3CRET-VALEUR", "secret", true)));
        corps.put("alertRule", Map.of("onFailure", true, "onOverrun", false, "overrunFactor", 2,
                "webhookUrl", "https://hooks.exemple/SECRET-WEBHOOK"));
        mvc.perform(put("/api/v1/chains/" + chainId + "/design").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)))
                .andExpect(status().isOk());
    }

    private String exporter(long chainId) throws Exception {
        return mvc.perform(get("/api/v1/chains/" + chainId + "/export"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    /** Le secret exporté n'a pas de valeur : on lui en donne une (variable claire) pour importer sans {@code secretValues}. */
    private static String secretEnClair(String yaml) {
        return yaml.replaceAll("(?m)^(\\s*)secret: true", "$1secret: false\n$1value: x");
    }

    private ResultActions importer(String code, String yaml, boolean dryRun) throws Exception {
        return mvc.perform(post("/api/v1/environments/" + code + "/import?dryRun=" + dryRun)
                .header("X-Operator", "alice").contentType("application/yaml").content(yaml));
    }

    // ---- tests ----

    @Test
    void exportSansSecretNiWebhook() throws Exception {
        String s = suffixe();
        long env = environnement("EXP" + s);
        long chain = chaine(env, "facturation");
        concevoir(chain);

        String yaml = exporter(chain);

        assertThat(yaml).startsWith("format: schedctl/1").contains("name: facturation", "ref: extraire",
                "name: job-extraire", "taskPayload: echo extraire", "cronExpression: 0 0 2 * * *", "name: REGION", "value: eu",
                "name: TOKEN", "onFailure: true");
        assertThat(yaml).doesNotContain("S3CRET-VALEUR", "SECRET-WEBHOOK", "webhook");
    }

    @Test
    void allerRetourCreeLaChaineDansUnAutreEnvironnement() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        String yaml = exporter(chain);

        importer("CIB" + s, yaml, false)
                .andExpect(status().isBadRequest()) // le secret TOKEN n'a pas de valeur dans la cible
                .andExpect(jsonPath("$.problems[0].ref").value("variable:1"));
        assertThat(chainRepository.findByEnvironmentIdOrderByName(cible)).isEmpty(); // rien d'écrit

        importer("CIB" + s, secretEnClair(yaml), false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("CREEE"))
                .andExpect(jsonPath("$.chains[0].steps").value(2));

        var creees = chainRepository.findByEnvironmentIdOrderByName(cible);
        assertThat(creees).hasSize(1);
        long id = creees.get(0).getId();
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(id))
                .extracting(ChainStep::getName).containsExactlyInAnyOrder("extraire", "charger");
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, id)).hasSize(1);
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, id))
                .extracting(Variable::getName).containsExactly("REGION", "TOKEN");
        assertThat(auditRepository.findAll()).anyMatch(a -> "IMPORT_CHAIN".equals(a.getAction())
                && ("chain " + id).equals(a.getTarget()));
    }

    @Test
    void miseAJourConserveLesIdentifiantsEtLesSecrets() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        long cibleChain = chaine(cible, "facturation");
        concevoir(cibleChain);
        List<Long> idsAvant = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(cibleChain)
                .stream().map(ChainStep::getId).toList();
        long versionAvant = chainRepository.currentVersion(cibleChain);
        JobTrigger declencheur = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, cibleChain).get(0);

        String yaml = exporter(chain).replace("echo extraire", "echo extraire v2");
        importer("CIB" + s, yaml, false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("MISE_A_JOUR"))
                .andExpect(jsonPath("$.chains[0].chainId").value(cibleChain));

        assertThat(chainRepository.currentVersion(cibleChain)).isEqualTo(versionAvant + 1);
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(cibleChain))
                .extracting(ChainStep::getId).containsExactlyInAnyOrderElementsOf(idsAvant);
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(cibleChain).stream()
                .filter(st -> st.getName().equals("extraire")).findFirst().orElseThrow().getJob().getTaskPayload())
                .isEqualTo("echo extraire v2");
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, cibleChain).stream()
                .filter(Variable::isSecret).findFirst().orElseThrow().getValue()).isEqualTo("S3CRET-VALEUR");
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, cibleChain))
                .extracting(JobTrigger::getId).containsExactly(declencheur.getId());
        // le webhook de la cible n'est pas écrasé
        assertThat(mvc.perform(get("/api/v1/chains/" + cibleChain + "/alert-rule")).andReturn().getResponse()
                .getContentAsString()).contains("SECRET-WEBHOOK");
    }

    @Test
    void dryRunNEcritRien() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        String yaml = secretEnClair(exporter(chain));

        importer("CIB" + s, yaml, true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.chains[0].action").value("CREEE"));

        assertThat(chainRepository.findByEnvironmentIdOrderByName(cible)).isEmpty();
    }

    @Test
    void documentInvalide400() throws Exception {
        String s = suffixe();
        environnement("CIB" + s);
        importer("CIB" + s, "format: schedctl/1\nchains: [", false).andExpect(status().isBadRequest());
        importer("CIB" + s, "format: autre/9\nchains: []", false).andExpect(status().isBadRequest());
        importer("CIB" + s, "format: schedctl/1\nchaines: []", false).andExpect(status().isBadRequest());
        importer("CIB" + s, "format: schedctl/1\nchains:\n- name: x\n  steps:\n  - {ref: a, name: a, job: {name: j, type: SHELL, agent: inconnu}}",
                false).andExpect(status().isBadRequest()).andExpect(jsonPath("$.problems[0].field").value("agent"));
        mvc.perform(post("/api/v1/environments/INCONNU" + s + "/import").contentType("application/yaml")
                .content("format: schedctl/1\nchains: []")).andExpect(status().isNotFound());
    }

    @Test
    void promotionAvecSecretsFournis() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);

        mvc.perform(post("/api/v1/chains/" + chain + "/promote").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("to", "CIB" + s))))
                .andExpect(status().isBadRequest());
        assertThat(chainRepository.findByEnvironmentIdOrderByName(cible)).isEmpty();

        mvc.perform(post("/api/v1/chains/" + chain + "/promote").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("to", "CIB" + s, "secretValues", Map.of("TOKEN", "valeur-prod")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("CREEE"));
        long id = chainRepository.findByEnvironmentIdOrderByName(cible).get(0).getId();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, id).stream()
                .filter(Variable::isSecret).findFirst().orElseThrow().getValue()).isEqualTo("valeur-prod");
        // aucune valeur de secret ni de webhook dans l'audit
        assertThat(auditRepository.findAll()).noneMatch(a -> a.getDetails() != null
                && (a.getDetails().contains("valeur-prod") || a.getDetails().contains("SECRET-WEBHOOK")));
        assertThat(auditRepository.findAll()).anyMatch(a -> "PROMOTE_CHAIN".equals(a.getAction()));
    }

    @Test
    void promotionDeLEnvironnementEntier() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        environnement("CIB" + s);
        long c1 = chaine(src, "un");
        chaine(src, "deux"); // sans conception : promue vide
        concevoir(c1);

        mvc.perform(post("/api/v1/environments/SRC" + s + "/promote").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("to", "CIB" + s, "chains", List.of("deux")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains.length()").value(1))
                .andExpect(jsonPath("$.chains[0].name").value("deux"));
    }

    @Test
    void promotionVersLeMemeEnvironnementRefusee() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long chain = chaine(src, "facturation");
        mvc.perform(post("/api/v1/chains/" + chain + "/promote").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("to", "SRC" + s))))
                .andExpect(status().isBadRequest());
    }

    // ---- proposition obligatoire : l'import propose, il ne publie pas ----

    private JsonNode proposition(long id) throws Exception {
        return lire(mvc.perform(get("/api/v1/proposals/" + id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    @Test
    void propositionObligatoireImportProposeSansPublier() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        long cibleChain = chaine(cible, "facturation");
        concevoir(cibleChain);
        long versionAvant = chainRepository.currentVersion(cibleChain);
        String yaml = exporter(chain).replace("echo extraire", "echo extraire v2");
        long auditAvant = auditRepository.count();

        proprietes.getPublication().setPropositionObligatoire(true);
        String reponse = importer("CIB" + s, yaml, false).andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("PROPOSEE"))
                .andExpect(jsonPath("$.chains[0].chainId").value(cibleChain))
                .andExpect(jsonPath("$.chains[0].propositionId").isNumber())
                .andReturn().getResponse().getContentAsString();

        // rien n'est publié : version, payload et audit de publication inchangés
        assertThat(chainRepository.currentVersion(cibleChain)).isEqualTo(versionAvant);
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(cibleChain).stream()
                .filter(st -> st.getName().equals("extraire")).findFirst().orElseThrow().getJob().getTaskPayload())
                .isEqualTo("echo extraire");
        assertThat(auditRepository.findAll().stream().skip(auditAvant)).noneMatch(a -> "PUBLISH_CHAIN_DESIGN".equals(a.getAction()));

        // l'instantané est au format du brouillon du front (ref s<id> des étapes existantes, sections complètes)
        long idProp = lire(reponse).get("chains").get(0).get("propositionId").asLong();
        JsonNode p = proposition(idProp);
        assertThat(p.get("status").asText()).isEqualTo("PROPOSED");
        JsonNode etat = p.get("state");
        assertThat(etat.get("format").asInt()).isEqualTo(2);
        assertThat(etat.get("nextNew").asInt()).isGreaterThanOrEqualTo(1);
        long idExtraire = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(cibleChain).stream()
                .filter(st -> st.getName().equals("extraire")).findFirst().orElseThrow().getId();
        JsonNode etape = null;
        for (JsonNode e : etat.get("steps")) {
            if (e.get("ref").asText().equals("s" + idExtraire)) { etape = e; }
        }
        assertThat(etape).isNotNull();
        assertThat(etape.get("id").asLong()).isEqualTo(idExtraire);
        assertThat(etape.get("name").asText()).isEqualTo("extraire");
        assertThat(etape.get("job").get("fields").get("taskPayload").asText()).isEqualTo("echo extraire v2");
        assertThat(etape.get("job").get("fields").get("type").asText()).isEqualTo("SHELL");
        assertThat(etape.get("job").get("fields").get("applicationId").isNumber()).isTrue();
        assertThat(etat.get("edges").get(0).get("condition").asText()).isEqualTo("ON_SUCCESS");
        assertThat(etat.get("edges").get(0).get("fromRef").asText()).isEqualTo("s" + idExtraire);
        // sections : champs nullables explicitement présents ; secret sans valeur ; webhook jamais dans l'instantané
        assertThat(etat.get("triggers").get(0).get("fields").has("calendarId")).isTrue();
        assertThat(etat.get("triggers").get(0).get("fields").get("scheduleType").asText()).isEqualTo("CRON");
        JsonNode token = null;
        for (JsonNode v : etat.get("variables")) {
            if (v.get("name").asText().equals("TOKEN")) { token = v; }
        }
        assertThat(token).isNotNull();
        assertThat(token.get("secret").asBoolean()).isTrue();
        assertThat(token.has("value") && token.get("value").isNull()).isTrue();
        assertThat(etat.get("alertRule").get("webhookUrl").isNull()).isTrue();
        assertThat(etat.get("webhook").asText()).isEqualTo("publiee");
        assertThat(p.toString()).doesNotContain("SECRET-WEBHOOK", "S3CRET-VALEUR");
        assertThat(auditRepository.findAll()).anyMatch(a -> "IMPORT_CHAIN".equals(a.getAction())
                && a.getDetails() != null && a.getDetails().contains("proposition"));
        assertThat(auditRepository.findAll()).noneMatch(a -> a.getDetails() != null
                && (a.getDetails().contains("SECRET-WEBHOOK") || a.getDetails().contains("S3CRET-VALEUR")));
    }

    @Test
    void propositionObligatoireImportCreeLaChaineVideEtPropose() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        String yaml = secretEnClair(exporter(chain));

        proprietes.getPublication().setPropositionObligatoire(true);
        importer("CIB" + s, yaml, false).andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("PROPOSEE"))
                .andExpect(jsonPath("$.chains[0].steps").value(2));

        var creees = chainRepository.findByEnvironmentIdOrderByName(cible);
        assertThat(creees).hasSize(1);
        long id = creees.get(0).getId();
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(id)).isEmpty(); // chaîne vide
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, id)).isEmpty();
        JsonNode liste = lire(mvc.perform(get("/api/v1/chains/" + id + "/proposals")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(liste).hasSize(1);
        JsonNode etat = proposition(liste.get(0).get("id").asLong()).get("state");
        assertThat(etat.get("steps")).hasSize(2);
        assertThat(etat.get("steps").get(0).get("ref").asText()).startsWith("n"); // étapes nouvelles : refs n<k>
        assertThat(etat.get("steps").get(0).has("id")).isFalse();
        assertThat(etat.get("triggers").get(0).get("key").asText()).startsWith("tn");
    }

    @Test
    void propositionObligatoireRefuseLesValeursDeSecret() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        long auditAvant = auditRepository.count();
        long propsAvant = propositionRepository.count();

        proprietes.getPublication().setPropositionObligatoire(true);
        mvc.perform(post("/api/v1/chains/" + chain + "/promote").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("to", "CIB" + s, "secretValues", Map.of("TOKEN", "valeur-prod")))))
                .andExpect(status().isBadRequest());
        // un secret écrit en clair dans le document (variable secrète avec valeur) est refusé de la même façon
        importer("CIB" + s, exporter(chain).replaceAll("(?m)^(\\s*)secret: true", "$1secret: true\n$1value: en-clair"), false)
                .andExpect(status().isBadRequest());
        // et un secret absent de la cible, sans valeur possible, est signalé
        importer("CIB" + s, exporter(chain), false).andExpect(status().isBadRequest());

        assertThat(chainRepository.findByEnvironmentIdOrderByName(cible)).isEmpty();
        assertThat(propositionRepository.count()).isEqualTo(propsAvant);
        assertThat(auditRepository.count()).isEqualTo(auditAvant);
    }

    @Test
    void propositionObligatoireDryRunNEcritRien() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        long cibleChain = chaine(cible, "facturation");
        concevoir(cibleChain);
        long nouvelle = chaine(cible, "autre");
        String yaml = exporter(chain);
        long auditAvant = auditRepository.count();
        long propsAvant = propositionRepository.count();
        long versionAvant = chainRepository.currentVersion(cibleChain);

        proprietes.getPublication().setPropositionObligatoire(true);
        importer("CIB" + s, yaml, true).andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.chains[0].action").value("PROPOSEE"))
                .andExpect(jsonPath("$.chains[0].propositionId").doesNotExist());
        // création simulée : le document nomme une chaîne absente de la cible
        importer("CIB" + s, secretEnClair(yaml).replace("name: facturation", "name: inconnue" + s), true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("PROPOSEE"));

        assertThat(propositionRepository.count()).isEqualTo(propsAvant);
        assertThat(auditRepository.count()).isEqualTo(auditAvant);
        assertThat(chainRepository.currentVersion(cibleChain)).isEqualTo(versionAvant);
        assertThat(chainRepository.findByEnvironmentIdOrderByName(cible)).hasSize(2); // aucune chaîne créée
        assertThat(nouvelle).isPositive();
    }

    @Test
    void propositionObligatoirePromotionPropose() throws Exception {
        String s = suffixe();
        long src = environnement("SRC" + s);
        long cible = environnement("CIB" + s);
        long chain = chaine(src, "facturation");
        concevoir(chain);
        long cibleChain = chaine(cible, "facturation");
        concevoir(cibleChain);
        long versionAvant = chainRepository.currentVersion(cibleChain);

        proprietes.getPublication().setPropositionObligatoire(true);
        mvc.perform(post("/api/v1/chains/" + chain + "/promote").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("to", "CIB" + s))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains[0].action").value("PROPOSEE"))
                .andExpect(jsonPath("$.chains[0].propositionId").isNumber());

        assertThat(chainRepository.currentVersion(cibleChain)).isEqualTo(versionAvant);
        assertThat(auditRepository.findAll()).anyMatch(a -> "PROMOTE_CHAIN".equals(a.getAction())
                && a.getDetails() != null && a.getDetails().contains("proposition"));
    }
}
