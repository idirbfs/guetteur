package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Les écrans jobs, déclencheurs, variables et règles d'alerte tracent l'auteur et le détail des changements. */
@SpringBootTest
@AutoConfigureMockMvc
class DesignCrudAuditTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired AuditLogRepository auditLogRepository;

    @Test
    void modifierUnJobTraceAncienneEtNouvelleValeur() throws Exception {
        Application app = application("DA-JOB");
        String corps = "{\"applicationId\":" + app.getId() + ",\"name\":\"extraction\",\"type\":\"SHELL\","
                + "\"taskPayload\":\"echo 1\",\"timeoutSeconds\":60}";
        String reponse = mvc.perform(post("/api/v1/jobs").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON).content(corps))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();
        AuditLog creation = unique("CREATE_JOB", "job " + id);
        assertThat(creation.getWho()).isEqualTo("alice");
        assertThat(creation.getDetails()).contains("extraction").contains(String.valueOf(id));

        mvc.perform(put("/api/v1/jobs/" + id).header("X-Operator", "bob")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(corps.replace("\"timeoutSeconds\":60", "\"timeoutSeconds\":120")))
                .andExpect(status().isOk());

        AuditLog maj = unique("UPDATE_JOB", "job " + id);
        assertThat(maj.getWho()).isEqualTo("bob");
        assertThat(maj.getDetails()).contains("timeoutSeconds 60 → 120").doesNotContain("taskPayload");

        mvc.perform(put("/api/v1/jobs/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content(corps.replace("\"timeoutSeconds\":60", "\"timeoutSeconds\":120")))
                .andExpect(status().isOk());
        assertThat(auditLogRepository.findAll().stream()
                .filter(l -> l.getAction().equals("UPDATE_JOB") && l.getTarget().equals("job " + id))
                .filter(l -> l.getWho().equals("console")).findFirst().orElseThrow().getDetails())
                .isEqualTo("aucun changement");

        mvc.perform(delete("/api/v1/jobs/" + id).header("X-Operator", "bob")).andExpect(status().isOk());
        assertThat(unique("DELETE_JOB", "job " + id).getDetails()).contains("extraction");
    }

    @Test
    void variableSecreteJamaisEnClairDansLAudit() throws Exception {
        Application app = application("DA-VAR");
        String reponse = mvc.perform(post("/api/v1/variables").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(variable(app, "TOKEN", "s3cr3t-initial", true)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("***"))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();

        mvc.perform(put("/api/v1/variables/" + id).header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(variable(app, "TOKEN", "s3cr3t-nouveau", true)))
                .andExpect(status().isOk());
        // retrait du secret : ni l'ancienne ni la nouvelle valeur
        mvc.perform(put("/api/v1/variables/" + id).header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(variable(app, "TOKEN", "s3cr3t-clair", false)))
                .andExpect(status().isOk());

        List<AuditLog> logs = auditLogRepository.findAll().stream()
                .filter(l -> l.getTarget().equals("variable " + id)).toList();
        assertThat(logs).hasSize(3);
        for (AuditLog l : logs) {
            assertThat(l.getDetails()).doesNotContain("s3cr3t");
        }
        assertThat(unique("CREATE_VARIABLE", "variable " + id).getDetails()).contains("secret « TOKEN » créé");
        assertThat(logs.stream().filter(l -> l.getAction().equals("UPDATE_VARIABLE")).map(AuditLog::getDetails)
                .toList()).anyMatch(d -> d.contains("valeur modifiée"));

        // variable non secrète : anciennes et nouvelles valeurs tracées
        String r2 = mvc.perform(post("/api/v1/variables").contentType(MediaType.APPLICATION_JSON)
                        .content(variable(app, "ENV", "dev", false)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id2 = ((Number) com.jayway.jsonpath.JsonPath.read(r2, "$.id")).longValue();
        mvc.perform(put("/api/v1/variables/" + id2).contentType(MediaType.APPLICATION_JSON)
                .content(variable(app, "ENV", "prod", false))).andExpect(status().isOk());
        assertThat(unique("UPDATE_VARIABLE", "variable " + id2).getDetails()).contains("value dev → prod");
    }

    @Test
    void supprimerUnDeclencheurTrace() throws Exception {
        Application app = application("DA-TRG");
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-DA-TRG");
        chain = chainRepository.save(chain);
        String reponse = mvc.perform(post("/api/v1/triggers").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + chain.getId() + ",\"scheduleType\":\"MANUAL\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();
        assertThat(unique("CREATE_TRIGGER", "trigger " + id).getWho()).isEqualTo("alice");

        mvc.perform(put("/api/v1/triggers/" + id).header("X-Operator", "bob")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + chain.getId() + ",\"scheduleType\":\"CYCLIC\",\"cycleSeconds\":300}"))
                .andExpect(status().isOk());
        assertThat(unique("UPDATE_TRIGGER", "trigger " + id).getDetails())
                .contains("scheduleType MANUAL → CYCLIC").contains("cycleSeconds null → 300");

        mvc.perform(delete("/api/v1/triggers/" + id).header("X-Operator", "carol")).andExpect(status().isOk());
        AuditLog log = unique("DELETE_TRIGGER", "trigger " + id);
        assertThat(log.getWho()).isEqualTo("carol");
        assertThat(log.getDetails()).contains(String.valueOf(id));
    }

    @Test
    void modifierUneRegleDAlerteTrace() throws Exception {
        Application app = application("DA-ALR");
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-DA-ALR");
        chain = chainRepository.save(chain);
        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/alert-rule").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"onFailure\":true,\"onOverrun\":true,\"overrunFactor\":3.0}"))
                .andExpect(status().isOk());
        AuditLog log = unique("UPDATE_ALERT_RULE", "chain " + chain.getId());
        assertThat(log.getWho()).isEqualTo("alice");
        assertThat(log.getDetails()).contains("onOverrun false → true").contains("overrunFactor 2.0 → 3.0");
    }

    private String variable(Application app, String nom, String valeur, boolean secret) {
        return "{\"scope\":\"APPLICATION\",\"scopeId\":" + app.getId() + ",\"name\":\"" + nom
                + "\",\"value\":\"" + valeur + "\",\"secret\":" + secret + "}";
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private AuditLog unique(String action, String cible) {
        List<AuditLog> logs = auditLogRepository.findAll().stream()
                .filter(l -> l.getAction().equals(action) && l.getTarget().equals(cible)).toList();
        assertThat(logs).as(action + " sur " + cible).hasSize(1);
        return logs.get(0);
    }
}
