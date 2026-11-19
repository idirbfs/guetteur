package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sans {@code scheduler.email.ca-file}, un serveur SMTP au certificat inconnu du JVM est REFUSÉ : la validation TLS
 * est active par défaut (contrepartie de {@link EmailExecutorTest}, où le même certificat est accepté via le fichier PEM).
 */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionTestSmtpSansAutoriteTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement propre au test (code = code de l'application de test, préfixe des secrets). */
    private com.homelab.app.domain.Environment environnementD(com.homelab.app.domain.Application a) {
        return envRepoD.save(new com.homelab.app.domain.Environment(a.getCode()));
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    @Test
    void certificatInconnuDuJvmRefuseParDefaut() throws Exception {
        TlsDeTest.caPem(); // génère le certificat et configure le keystore du serveur de test
        GreenMail serveur = new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTPS));
        serveur.start();
        try {
            Application a = new Application();
            a.setCode("TLS" + System.nanoTime());
            a.setName("Sans autorité");
            a = applicationRepository.save(a);
            Connexion c = new Connexion();
            c.setEnvironment(environnementD(a));
            c.setName("relais");
            c.setType(ConnexionType.SMTP);
            c.setHost("localhost");
            c.setPort(serveur.getSmtps().getPort());
            c.setOptions("{\"ssl\":true,\"from\":\"ordonnanceur@homelab.local\"}");
            c = connexionRepository.save(c);

            MvcResult r = mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                    .andExpect(status().isOk()).andReturn();
            String corps = r.getResponse().getContentAsString();
            assertThat(MAPPER.readTree(corps).get("ok").asBoolean()).as(corps).isFalse();
            assertThat(corps).containsIgnoringCase("PKIX");
        } finally {
            serveur.stop();
        }
    }
}
