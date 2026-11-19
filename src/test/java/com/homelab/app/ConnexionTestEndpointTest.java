package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.scheduler.run.executors.SshExecutor;
import com.homelab.app.scheduler.secrets.EnvSecretProvider;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /connexions/{id}/test : diagnostic d'une connexion sans lancer de job, jamais de secret dans la réponse. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionTestEndpointTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement propre au test (code = code de l'application de test, préfixe des secrets). */
    private com.homelab.app.domain.Environment environnementD(com.homelab.app.domain.Application a) {
        return envRepoD.save(new com.homelab.app.domain.Environment(a.getCode()));
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "tr0p-secret";

    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(nom -> nom != null && nom.endsWith("_pwd") ? SECRET : null);
        }
    }

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    private Connexion connexion(ConnexionType type, String secretRef, Map<String, Object> options, Integer port)
            throws Exception {
        Application a = new Application();
        a.setCode("TST" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        a.setName("App test");
        a = applicationRepository.save(a);
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(a));
        c.setName("cible");
        c.setType(type);
        c.setUsername(type == ConnexionType.JDBC ? "sa" : "scheduler");
        c.setHost("127.0.0.1");
        c.setPort(port);
        c.setSecretRef(secretRef == null ? null : a.getCode() + "_" + secretRef);
        c.setOptions(MAPPER.writeValueAsString(options));
        return connexionRepository.save(c);
    }

    private MvcResult tester(Connexion c) throws Exception {
        return mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk()).andReturn();
    }

    @Test
    void testJdbcReussi() throws Exception {
        Connexion c = connexion(ConnexionType.JDBC, null,
                Map.of("url", "jdbc:h2:mem:tst" + System.nanoTime() + ";DB_CLOSE_DELAY=-1"), null);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void testJdbcEchecSansSecret() throws Exception {
        // l'URL en erreur reprend le secret : sans masquage, il serait renvoyé
        Connexion c = connexion(ConnexionType.JDBC, "pwd",
                Map.of("url", "jdbc:h2:tcp://127.0.0.1:1/base_" + SECRET), null);
        MvcResult r = tester(c);
        assertThat(MAPPER.readTree(r.getResponse().getContentAsString()).get("ok").asBoolean()).isFalse();
        assertThat(r.getResponse().getContentAsString()).doesNotContain(SECRET);
    }

    @Test
    void testJdbcSecretIntrouvable() throws Exception {
        Connexion c = connexion(ConnexionType.JDBC, "absente", Map.of("url", "jdbc:h2:mem:x"), null);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.endsWith("_absente")));
    }

    @Test
    void testSshEmpreinteInattendue() throws Exception {
        SshServer serveur = SshServer.setUpDefaultServer();
        serveur.setPort(0);
        serveur.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
        serveur.setPasswordAuthenticator((u, p, s) -> true);
        serveur.start();
        try {
            Connexion c = connexion(ConnexionType.SSH, "pwd",
                    Map.of("hostKeySha256", "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "auth", "PASSWORD"),
                    serveur.getPort());
            mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false))
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("Empreinte de clé d'hôte inattendue")));
        } finally {
            serveur.stop(true);
        }
    }

    @Test
    void testSshReussi() throws Exception {
        SshServer serveur = SshServer.setUpDefaultServer();
        serveur.setPort(0);
        SimpleGeneratorHostKeyProvider cles = new SimpleGeneratorHostKeyProvider();
        serveur.setKeyPairProvider(cles);
        serveur.setPasswordAuthenticator((u, p, s) -> "scheduler".equals(u) && SECRET.equals(p));
        serveur.start();
        try {
            String empreinte = SshExecutor.empreinte(cles.loadKeys(null).iterator().next().getPublic());
            Connexion c = connexion(ConnexionType.SSH, "pwd",
                    Map.of("hostKeySha256", empreinte, "auth", "PASSWORD"), serveur.getPort());
            mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        } finally {
            serveur.stop(true);
        }
    }
}
