package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.DroitRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Droits par environnement ({@code ENV:<code>}) et par application ({@code APP:<id>}) : codes, catalogue et routes. */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class DroitsEnvironnementApplicationTest extends AbstractVersionsTest {

    private static final AtomicInteger N = new AtomicInteger();

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired EnvironmentRepository environnements;
    @Autowired DroitRepository droitRepository;

    DroitsDeTest droits;
    String suffixe;
    Application app;
    Chain chaineA;
    Chain chaineB;

    @BeforeEach
    void preparer() {
        droits = new DroitsDeTest(contexte);
        suffixe = "DE" + N.incrementAndGet() + (System.nanoTime() % 100000);
        app = application("DEA" + suffixe);
        droits.cataloguer(app);
        chaineA = chaine(app, "chaine-a-" + suffixe);
        chaineB = chaine(app, "chaine-b-" + suffixe);
    }

    @Test
    void codesEnvironnementEtApplicationSontAnalyses() {
        CodeDroit env = CodeDroit.parse("ENV:PROD:CHAINE:READ");
        assertThat(env.deEnvironnement()).isTrue();
        assertThat(env.portee()).isEqualTo("ENV:PROD");
        assertThat(env.code()).isEqualTo("ENV:PROD:CHAINE:READ");
        CodeDroit chaine = CodeDroit.parse("APP:42:JOB:WRITE");
        assertThat(chaine.deApplication()).isTrue();
        assertThat(CodeDroit.parse("GLOBAL:ADMINISTRATION:READ").global()).isTrue();
        assertThatThrownBy(() -> CodeDroit.parse("APP:abc:JOB:WRITE")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CodeDroit.parse("ENV:pr od:JOB:WRITE")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lesDroitsDUneApplicationSontCreesEtLimitesAElle() throws Exception {
        String portee = CodeDroit.porteeApplication(chaineA.getId());
        assertThat(droitRepository.findByPortee(portee)).isEmpty();
        droits.utilisateur("u0-" + suffixe, portee + ":CHAINE:READ"); // complète le catalogue
        assertThat(droitRepository.findByPortee(portee)).isNotEmpty()
                .noneMatch(d -> d.codeDroit().type().name().equals("CONNEXION"));
    }

    @Test
    void droitApplicationNeDonneQueCetteApplication() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("u1-" + suffixe,
                CodeDroit.porteeApplication(chaineA.getId()) + ":CHAINE:READ");
        mvc.perform(get("/api/chains/" + chaineA.getId()).with(jeton)).andExpect(status().isOk());
        mvc.perform(get("/api/chains/" + chaineB.getId()).with(jeton)).andExpect(status().isForbidden());
    }

    @Test
    void droitEnvironnementCouvreSesApplicationsMaisPasLesAutres() throws Exception {
        Environment autre = environnements.save(new Environment("DEV" + N.incrementAndGet() + (System.nanoTime() % 10000)));
        Chain horsEnv = chaine(app, "chaine-c-" + suffixe);
        horsEnv.setEnvironment(autre);
        chainRepository.save(horsEnv);
        String codeEnv = chaineA.getEnvironmentCode();
        RequestPostProcessor jeton = droits.utilisateur("u2-" + suffixe,
                CodeDroit.porteeEnvironnement(codeEnv) + ":CHAINE:READ");
        mvc.perform(get("/api/chains/" + chaineA.getId()).with(jeton)).andExpect(status().isOk());
        mvc.perform(get("/api/chains/" + horsEnv.getId()).with(jeton)).andExpect(status().isForbidden());
    }
}
