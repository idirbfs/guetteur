package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Le test d'une connexion exige {@code CONNEXION:WRITE} sur l'application (un lecteur reçoit 403). */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class ConnexionTestAclTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement propre au test (code = code de l'application de test, préfixe des secrets). */
    private com.homelab.app.domain.Environment environnementD(com.homelab.app.domain.Application a) {
        return envRepoD.save(new com.homelab.app.domain.Environment(a.getCode()));
    }

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mockMvc;
    @Autowired ApplicationContext contexte;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    @Test
    void unLecteurNePeutPasTester() throws Exception {
        Application a = new Application();
        a.setCode("ACL" + System.nanoTime());
        a.setName("Acl");
        a = applicationRepository.save(a);
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(a));
        c.setName("cible");
        c.setType(ConnexionType.JDBC);
        c.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        c = connexionRepository.save(c);
        final String code = a.getCode();

        DroitsDeTest droits = new DroitsDeTest(contexte);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")
                        .with(droits.utilisateur("lecteur-" + code, "ENV:" + code + ":CONNEXION:READ")))
                .andExpect(status().isForbidden());
        // le droit d'écriture sur la connexion suffit : le test part (ok=false, la cible n'existe pas, mais 200)
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")
                        .with(droits.utilisateur("redacteur-" + code, "ENV:" + code + ":CONNEXION:WRITE")))
                .andExpect(status().isOk());
    }
}
