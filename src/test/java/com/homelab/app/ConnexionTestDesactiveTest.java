package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Drapeaux coupés : le test de connexion l'indique au lieu d'échouer. */
@SpringBootTest(properties = {"scheduler.sql.enabled=false", "scheduler.ssh.enabled=false",
        "scheduler.message.enabled=false",
        "scheduler.email.enabled=false"})
@AutoConfigureMockMvc
class ConnexionTestDesactiveTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement propre au test (code = code de l'application de test, préfixe des secrets). */
    private com.homelab.app.domain.Environment environnementD(com.homelab.app.domain.Application a) {
        return envRepoD.save(new com.homelab.app.domain.Environment(a.getCode()));
    }

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    private Connexion connexion(ConnexionType type) {
        Application a = new Application();
        a.setCode("OFF" + System.nanoTime());
        a.setName("Off");
        a = applicationRepository.save(a);
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(a));
        c.setName("cible");
        c.setType(type);
        c.setOptions(switch (type) {
            case JDBC -> "{\"url\":\"jdbc:h2:mem:x\"}";
            case SSH -> "{\"hostKeySha256\":\"SHA256:x\"}";
            case KAFKA -> "{\"securityProtocol\":\"PLAINTEXT\"}";
            case SMTP -> "{\"from\":\"ordonnanceur@homelab.local\"}";
        });
        return connexionRepository.save(c);
    }

    @Test
    void typeJdbcDesactive() throws Exception {
        Connexion c = connexion(ConnexionType.JDBC);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.message").value("Type désactivé : scheduler.sql.enabled"));
    }

    @Test
    void typeSshDesactive() throws Exception {
        Connexion c = connexion(ConnexionType.SSH);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.message").value("Type désactivé : scheduler.ssh.enabled"));
    }

    @Test
    void typeKafkaDesactive() throws Exception {
        Connexion c = connexion(ConnexionType.KAFKA);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.message").value("Type désactivé : scheduler.message.enabled"));
    }

    @Test
    void typeSmtpDesactive() throws Exception {
        Connexion c = connexion(ConnexionType.SMTP);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.message").value("Type désactivé : scheduler.email.enabled"));
    }
}
