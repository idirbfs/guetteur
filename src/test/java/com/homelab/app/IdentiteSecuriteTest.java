package com.homelab.app;

import com.homelab.app.config.SecurityConfig;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.securite.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Identité : groupe requis, synchronisation des utilisateurs, administrateur initial, validation azp, démarrage. */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "scheduler.security.enabled=true",
        "scheduler.security.admins-initiaux=chef",
})
class IdentiteSecuriteTest {

    @TestBean
    JwtDecoder jwtDecoder;

    static JwtDecoder jwtDecoder() {
        return token -> {
            throw new org.springframework.security.oauth2.jwt.BadJwtException("décodeur de test");
        };
    }

    @Autowired MockMvc mockMvc;
    @Autowired UtilisateurRepository utilisateurRepository;
    @Autowired VersionSecuriteRepository versionRepository;
    @Autowired TransactionTemplate tx;

    private static org.springframework.test.web.servlet.request.RequestPostProcessor jeton(
            String sujet, String identifiant, List<String> groupes) {
        return jwt().jwt(j -> j.subject(sujet).claim("preferred_username", identifiant)
                .claim("name", "Nom " + identifiant).claim("email", identifiant + "@homelab.local")
                .claim("groups", groupes));
    }

    private Utilisateur lire(String sujet) {
        return tx.execute(s -> {
            Utilisateur u = utilisateurRepository.findBySujet(sujet).orElse(null);
            if (u != null) {
                u.getProfils().size();
            }
            return u;
        });
    }

    @Test
    void horsGroupe403() throws Exception {
        String sujet = "hors-" + System.nanoTime();
        mockMvc.perform(get("/api/v1/applications").with(jeton(sujet, "intrus", List.of("autre"))))
                .andExpect(status().isForbidden())
                .andExpect(content().json("{\"error\":\"Accès à l'ordonnanceur non accordé\"}"));
        mockMvc.perform(get("/api/v1/applications").with(jwt().jwt(j -> j.subject(sujet))))
                .andExpect(status().isForbidden());
        assertThat(lire(sujet)).isNull();
    }

    @Test
    void premiereConnexionCreeUtilisateur() throws Exception {
        String sujet = "nouveau-" + System.nanoTime();
        long avant = versionRepository.lire();
        mockMvc.perform(get("/api/v1/applications").with(jeton(sujet, "alice", List.of("ordonnanceur"))));
        // la décision d'accès relève d'AppAuth (tâche suivante) : seul l'upsert est vérifié ici
        Utilisateur u = lire(sujet);
        assertThat(u).isNotNull();
        assertThat(u.getIdentifiant()).isEqualTo("alice");
        assertThat(u.getNom()).isEqualTo("Nom alice");
        assertThat(u.getEmail()).isEqualTo("alice@homelab.local");
        assertThat(u.getProfils()).isEmpty();
        assertThat(versionRepository.lire()).isEqualTo(avant);

        Instant premiere = u.getDerniereConnexion();
        mockMvc.perform(get("/api/v1/applications").with(jeton(sujet, "alice", List.of("ordonnanceur"))));
        assertThat(lire(sujet).getDerniereConnexion()).isEqualTo(premiere); // rafraîchie au plus toutes les 5 min
    }

    @Test
    void adminInitialRecoitAdmin() throws Exception {
        String sujet = "chef-" + System.nanoTime();
        long avant = versionRepository.lire();
        mockMvc.perform(get("/api/v1/applications").with(jeton(sujet, "chef", List.of("ordonnanceur"))));
        Utilisateur u = lire(sujet);
        assertThat(u.getProfils()).extracting(Profil::getCode).containsExactly("ADMIN");
        long apres = versionRepository.lire();
        assertThat(apres).isGreaterThan(avant);

        mockMvc.perform(get("/api/v1/applications").with(jeton(sujet, "chef", List.of("ordonnanceur"))));
        assertThat(lire(sujet).getProfils()).hasSize(1);
        assertThat(versionRepository.lire()).isEqualTo(apres); // déjà ADMIN : aucune écriture
    }

    @Test
    void azpEtrangerRefuse() {
        ValidateurAzp validateur = new ValidateurAzp("app0000-ui");
        assertThat(validateur.validate(jwtAvecAzp("app0000-ui")).hasErrors()).isFalse();
        OAuth2TokenValidatorResult etranger = validateur.validate(jwtAvecAzp("gitea"));
        assertThat(etranger.hasErrors()).isTrue();
        assertThat(validateur.validate(jwtAvecAzp(null)).hasErrors()).isTrue();
    }

    private static Jwt jwtAvecAzp(String azp) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "none").subject("s")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        if (azp != null) {
            b.claim("azp", azp);
        }
        return b.build();
    }

    @Test
    void demarrageRefuseSansAdminInitial() {
        SchedulerProperties props = new SchedulerProperties();
        props.getSecurity().setEnabled(true);
        props.getSecurity().setIssuerUri("https://keycloak.homelab.local/auth/realms/infra");
        assertThatThrownBy(() -> SecurityConfig.verifierAdminsInitiaux(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("admins-initiaux");
        props.getSecurity().setAdminsInitiaux(List.of("chef"));
        SecurityConfig.verifierAdminsInitiaux(props); // pas d'exception
    }
}
