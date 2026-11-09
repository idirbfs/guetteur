package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Écrans hérités Déclencheurs, Variables et Alertes : une écriture sur un élément rattaché à une chaîne
 * incrémente la version de la chaîne (sinon la publication suivante écraserait ou supprimerait en silence ce
 * que l'écran a fait) et s'inscrit dans l'audit sous la cible {@code chain <id>}, que lit l'onglet Historique.
 * Un déclencheur ciblant un job et une variable d'application ne touchent aucune chaîne.
 */
@SpringBootTest
@AutoConfigureMockMvc
class EcransHeritesSectionsTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired AuditLogRepository auditLogRepository;

    @Test
    void declencheurDeChaineIncrementeLaVersionEtSAuditeSurLaChaine() throws Exception {
        Chain chain = chaine("EH-TRG");
        String reponse = mvc.perform(post("/api/v1/triggers").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + chain.getId() + ",\"scheduleType\":\"CYCLIC\",\"cycleSeconds\":60}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(1L);

        mvc.perform(put("/api/triggers/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + chain.getId() + ",\"scheduleType\":\"CYCLIC\",\"cycleSeconds\":120}"))
                .andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(2L);

        mvc.perform(delete("/api/v1/triggers/" + id)).andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(3L);

        assertThat(audits("chain " + chain.getId())).extracting(AuditLog::getAction, AuditLog::getDetails)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("CREATE_TRIGGER", "déclencheur #" + id + " : CYCLIC créé"),
                        org.assertj.core.groups.Tuple.tuple("UPDATE_TRIGGER",
                                "déclencheur #" + id + " : cycleSeconds 60 → 120"),
                        org.assertj.core.groups.Tuple.tuple("DELETE_TRIGGER", "déclencheur #" + id + " : CYCLIC supprimé"));
        assertThat(audits("trigger " + id)).isEmpty();
    }

    @Test
    void declencheurDeplaceDUneChaineAUneAutreIncrementeLesDeux() throws Exception {
        Chain a = chaine("EH-DEPL-A");
        Chain b = chaine("EH-DEPL-B");
        JobTrigger t = trigger(TargetType.CHAIN, a.getId());

        mvc.perform(put("/api/v1/triggers/" + t.getId()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + b.getId() + ",\"scheduleType\":\"MANUAL\"}"))
                .andExpect(status().isOk());

        assertThat(chainRepository.currentVersion(a.getId())).isEqualTo(1L);
        assertThat(chainRepository.currentVersion(b.getId())).isEqualTo(1L);
        assertThat(audits("chain " + a.getId())).hasSize(1);
        assertThat(audits("chain " + b.getId())).singleElement().extracting(AuditLog::getDetails).asString()
                .contains("targetId " + a.getId() + " → " + b.getId());
    }

    @Test
    void declencheurCiblantUnJobNIncrementeRien() throws Exception {
        Chain chain = chaine("EH-JOB");
        // cible JOB dont l'id coïncide avec celui de la chaîne : rien ne doit toucher la chaîne
        JobTrigger t = trigger(TargetType.JOB, chain.getId());

        mvc.perform(put("/api/v1/triggers/" + t.getId()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetId\":" + chain.getId() + ",\"scheduleType\":\"CYCLIC\",\"cycleSeconds\":30}"))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/v1/triggers/" + t.getId())).andExpect(status().isOk());

        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
        assertThat(audits("chain " + chain.getId())).isEmpty();
        assertThat(audits("trigger " + t.getId())).extracting(AuditLog::getAction)
                .containsExactly("UPDATE_TRIGGER", "DELETE_TRIGGER");
    }

    @Test
    void variableDeChaineIncrementeLaVersionEtSAuditeSurLaChaine() throws Exception {
        Chain chain = chaine("EH-VAR");
        String reponse = mvc.perform(post("/api/v1/variables").contentType(MediaType.APPLICATION_JSON)
                        .content(variable("CHAIN", chain.getId(), "TOKEN", "s3cr3t-1", true)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(1L);

        mvc.perform(put("/api/v1/variables/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content(variable("CHAIN", chain.getId(), "TOKEN", "s3cr3t-2", true)))
                .andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(2L);

        mvc.perform(delete("/api/variables/" + id)).andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(3L);

        List<AuditLog> logs = audits("chain " + chain.getId());
        assertThat(logs).extracting(AuditLog::getAction)
                .containsExactly("CREATE_VARIABLE", "UPDATE_VARIABLE", "DELETE_VARIABLE");
        assertThat(logs).extracting(AuditLog::getDetails).containsExactly(
                "variable TOKEN : secret créé (id " + id + ")",
                "variable TOKEN : valeur modifiée",
                "variable TOKEN : supprimée (id " + id + ")");
        assertThat(logs).allSatisfy(l -> assertThat(l.getDetails()).doesNotContain("s3cr3t"));
        assertThat(audits("variable " + id)).isEmpty();
    }

    @Test
    void variableDApplicationNIncrementeAucuneChaine() throws Exception {
        Chain chain = chaine("EH-VARAPP");
        Long appId = chain.getApplication().getId();
        String reponse = mvc.perform(post("/api/v1/variables").contentType(MediaType.APPLICATION_JSON)
                        .content(variable("APPLICATION", appId, "ENV", "dev", false)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = ((Number) com.jayway.jsonpath.JsonPath.read(reponse, "$.id")).longValue();

        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
        assertThat(audits("variable " + id)).extracting(AuditLog::getAction).containsExactly("CREATE_VARIABLE");
    }

    @Test
    void regleDAlerteIncrementeLaVersion() throws Exception {
        Chain chain = chaine("EH-ALR");
        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/alert-rule").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"onFailure\":true}"))
                .andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(1L);
    }

    // ---- Outils ----

    private List<AuditLog> audits(String cible) {
        return auditLogRepository.findAll().stream().filter(l -> cible.equals(l.getTarget()))
                .sorted(Comparator.comparing(AuditLog::getId)).toList();
    }

    private Chain chaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(code);
        return chainRepository.save(chain);
    }

    private JobTrigger trigger(TargetType type, Long cible) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(type);
        t.setTargetId(cible);
        t.setScheduleType(ScheduleType.MANUAL);
        return triggerRepository.save(t);
    }

    private static String variable(String portee, Long scopeId, String nom, String valeur, boolean secret) {
        return "{\"scope\":\"" + portee + "\",\"scopeId\":" + scopeId + ",\"name\":\"" + nom
                + "\",\"value\":\"" + valeur + "\",\"secret\":" + secret + "}";
    }
}
