package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Connexions de type SMTP : validation des options, de l'hôte et du compte dans l'API. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionSmtpApiTest {

    /** Le nom d'une connexion est unique globalement (#281) : chaque test repart d'une table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.BeforeEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OPTIONS_TLS = "{\"starttls\":true,\"from\":\"ordonnanceur@homelab.local\"}";
    private static final String OPTIONS_CLAIR = "{\"from\":\"ordonnanceur@homelab.local\"}";

    @Autowired MockMvc mockMvc;

    @Autowired JobRepository jobRepository;
    @Autowired AuditLogRepository auditRepository;

    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.ChainRepository chainRepository;

    private Environment environnement() {
        return environmentRepository.save(new Environment("SM" + SEQ.incrementAndGet() + "_" + System.nanoTime() % 1_000_000_000L));
    }

    /** Rattache un job à une chaîne de l'environnement (le moteur résout les connexions par l'environnement de la chaîne). */
    private void rattacher(Job job, Environment env) {
        Environment legacy = new Environment();
        legacy.setCode("L" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        legacy = environmentRepository.save(legacy);
        Chain chaine = new Chain();
        chaine.setEnvironment(env);
        chaine.setName("chaine-" + SEQ.incrementAndGet());
        chaine = chainRepository.save(chaine);
        job.setChainId(chaine.getId());
    }

    /** Corps de requête : les champs {@code null} sont omis. */
    private String corps(Long appId, String nom, String host, Integer port, String username, String secretRef,
                         String options) throws Exception {
        var n = MAPPER.createObjectNode();
        n.put("environmentId", appId);
        n.put("name", nom);
        n.put("type", "SMTP");
        if (host != null) {
            n.put("host", host);
        }
        if (port != null) {
            n.put("port", port);
        }
        if (username != null) {
            n.put("username", username);
        }
        if (secretRef != null) {
            n.put("secretRef", secretRef);
        }
        if (options != null) {
            n.put("options", options);
        }
        return MAPPER.writeValueAsString(n);
    }

    private void refuse(Environment app, String host, Integer port, String username, String secretRef,
                        String options, String fragment) throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "x" + SEQ.incrementAndGet(), host, port, username, secretRef, options)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(fragment)));
    }

    private long creer(Environment app, String nom) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), nom, "smtp.homelab.local", 587, "scheduler",
                                app.getCode() + "-smtp/pwd", OPTIONS_TLS)))
                .andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString()).get("id").asLong();
    }

    @Test
    void creeEtLitUneConnexionSmtp() throws Exception {
        Environment app = environnement();
        long id = creer(app, "courrier");
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("SMTP"))
                .andExpect(jsonPath("$.host").value("smtp.homelab.local"))
                .andExpect(jsonPath("$.port").value(587))
                .andExpect(jsonPath("$.secretRef").value(app.getCode() + "-smtp/pwd"));
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void relaisSansCompteNiTlsAccepte() throws Exception {
        Environment app = environnement();
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "relais", "relais.local", null, null, null, OPTIONS_CLAIR)))
                .andExpect(status().isOk());
    }

    @Test
    void sansExpediteurRefuse400() throws Exception {
        refuse(environnement(), "smtp.local", null, null, null, "{\"starttls\":true}", "from");
        refuse(environnement(), "smtp.local", null, null, null, "{}", "from");
        refuse(environnement(), "smtp.local", null, null, null, null, "Options");
    }

    @Test
    void expediteurInvalideRefuse400() throws Exception {
        refuse(environnement(), "smtp.local", null, null, null, "{\"from\":\"pas une adresse\"}", "from");
        refuse(environnement(), "smtp.local", null, null, null, "{\"from\":\"a@x.fr\\r\\nBcc: v@y.fr\"}", "from");
        refuse(environnement(), "smtp.local", null, null, null, "{\"from\":\"Nom <a@x.fr>\"}", "from");
    }

    @Test
    void optionInconnueRefusee400() throws Exception {
        refuse(environnement(), "smtp.local", null, null, null,
                "{\"from\":\"a@x.fr\",\"startTLS\":true}", "Option SMTP inconnue : startTLS");
        refuse(environnement(), "smtp.local", null, null, null,
                "{\"from\":\"a@x.fr\",\"mail.smtp.ssl.trust\":\"*\"}", "Option SMTP inconnue");
    }

    @Test
    void booleensEtExclusionTlsRefuses400() throws Exception {
        refuse(environnement(), "smtp.local", null, null, null, "{\"from\":\"a@x.fr\",\"starttls\":\"oui\"}", "starttls");
        refuse(environnement(), "smtp.local", null, null, null, "{\"from\":\"a@x.fr\",\"ssl\":1}", "ssl");
        refuse(environnement(), "smtp.local", null, null, null,
                "{\"from\":\"a@x.fr\",\"ssl\":true,\"starttls\":true}", "ssl");
    }

    @Test
    void secretDansLesOptionsRefuse400() throws Exception {
        refuse(environnement(), "smtp.local", null, null, null,
                "{\"from\":\"a@x.fr\",\"password\":\"mdp\"}", "secretRef");
    }

    @Test
    void hoteEtPortInvalidesRefuses400() throws Exception {
        Environment app = environnement();
        refuse(app, null, null, null, null, OPTIONS_CLAIR, "hôte");
        refuse(app, "", null, null, null, OPTIONS_CLAIR, "hôte");
        refuse(app, "smtp local", null, null, null, OPTIONS_CLAIR, "hôte");
        refuse(app, "smtp.local\r\nX: y", null, null, null, OPTIONS_CLAIR, "hôte");
        refuse(app, "smtp.local", 0, null, null, OPTIONS_CLAIR, "port");
        refuse(app, "smtp.local", 70000, null, null, OPTIONS_CLAIR, "port");
    }

    @Test
    void compteExigeTls400() throws Exception {
        Environment app = environnement();
        refuse(app, "smtp.local", null, "scheduler", app.getCode() + "-smtp/pwd", OPTIONS_CLAIR, "TLS");
        refuse(app, "smtp.local", null, "scheduler", app.getCode() + "-smtp/pwd",
                "{\"from\":\"a@x.fr\",\"starttls\":false,\"ssl\":false}", "TLS");
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "tls-implicite", "smtp.local", 465, "scheduler",
                                app.getCode() + "-smtp/pwd", "{\"from\":\"a@x.fr\",\"ssl\":true}")))
                .andExpect(status().isOk());
    }

    @Test
    void utilisateurEtSecretVontEnsemble400() throws Exception {
        Environment app = environnement();
        refuse(app, "smtp.local", null, "scheduler", null, OPTIONS_TLS, "ensemble");
        refuse(app, "smtp.local", null, null, app.getCode() + "-smtp/pwd", OPTIONS_TLS, "ensemble");
    }

    @Test
    void referenceDeSecretHorsDeLEnvironnementRefusee400() throws Exception {
        refuse(environnement(), "smtp.local", null, "scheduler", "DB_PASSWORD", OPTIONS_TLS, "Référence de secret");
    }

    @Test
    void modificationValideAussiLesOptions() throws Exception {
        Environment app = environnement();
        long id = creer(app, "courrier");
        mockMvc.perform(put("/api/v1/connexions/" + id).contentType("application/json")
                        .content(corps(app.getId(), "courrier", "smtp.homelab.local", 587, "scheduler",
                                app.getCode() + "-smtp/pwd", OPTIONS_CLAIR)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void suppressionRefuseeSiUnJobEmailLaReference409() throws Exception {
        Environment app = environnement();
        long id = creer(app, "courrier");
        Job job = new Job();
        rattacher(job, app);
        job.setName("rapport-mensuel");
        job.setType(JobType.EMAIL);
        job.setTaskPayload("{\"connexion\":\"courrier\",\"to\":[\"a@x.fr\"],\"subject\":\"s\"}");
        jobRepository.save(job);

        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("rapport-mensuel")));

        jobRepository.delete(job);
        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void auditSansSecretNiOptions() throws Exception {
        Environment app = environnement();
        long id = creer(app, "courrier");
        List<AuditLog> entrees = auditRepository.findAll().stream()
                .filter(a -> ("connexion " + id).equals(a.getTarget())).toList();
        assertThat(entrees).hasSize(1);
        assertThat(entrees.get(0).getDetails()).doesNotContain(app.getCode() + "-smtp/pwd")
                .doesNotContain("ordonnanceur@homelab.local");
    }
}
