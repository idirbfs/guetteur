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
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Le test d'une connexion exige le droit d'écriture sur l'application (un lecteur reçoit 403). */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test", "scheduler.security.roles-claim=roles",
        "scheduler.security.apps-claim=apps"})
class ConnexionTestAclTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    @Test
    void unLecteurNePeutPasTester() throws Exception {
        Application a = new Application();
        a.setCode("ACL" + System.nanoTime());
        a.setName("Acl");
        a = applicationRepository.save(a);
        Connexion c = new Connexion();
        c.setApplication(a);
        c.setName("cible");
        c.setType(ConnexionType.JDBC);
        c.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        c = connexionRepository.save(c);
        final String code = a.getCode();

        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")
                        .with(jwt().jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("roles", List.of("reader")).claim("apps", List.of(code)))))
                .andExpect(status().isForbidden());
    }
}
