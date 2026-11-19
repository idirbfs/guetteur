package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Droits : la cible d'une sous-chaîne peut être dans une autre application, à condition que l'auteur de la
 * conception puisse y lire les chaînes ({@code CHAINE:READ}). Cible inconnue et cible interdite donnent le même refus (pas de sondage).
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class SubChainAclTest extends SubChainTestBase {

    /** Les jetons sont injectés par jwt() ; le décodeur OIDC réel n'est pas nécessaire. */
    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext contexte;

    @Test
    void cibleDansUneApplicationNonAutoriseeRefuseeSansRevelerSonExistence() throws Exception {
        Application a1 = app("SCA-1");
        Application a2 = app("SCA-2");
        Chain secrete = chain(a2, "chaine-secrete");
        Chain parent = chain(a1, "parent");

        // droit manquant nommé en 403 avant toute validation (spec §5.1) ; l'inconnue reste un 400
        String interdite = publier(parent, 0, a1, payload(secrete), concepteur("SCA-1"))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();
        String inconnue = publier(parent, 0, a1, "{\"chainId\": 987654321}", concepteur("SCA-1"))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();

        assertThat(interdite).contains("APP:" + secrete.getId() + ":CHAINE:READ").doesNotContain("chaine-secrete");
        assertThat(inconnue).contains("Chaîne cible introuvable");
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(parent.getId())).isEmpty();
    }

    @Test
    void cibleParNomDansUneApplicationNonAutoriseeEstAussiRefusee() throws Exception {
        Application a1 = app("SCA-N1");
        Application a2 = app("SCA-N2");
        Chain dwh = chain(a2, "dwh-nuit");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, "{\"chain\": \"dwh-nuit\", \"application\": \"SCA-N2\"}", concepteur("SCA-N1"))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(org.hamcrest.Matchers.containsString("APP:" + dwh.getId() + ":CHAINE:READ")));
    }

    @Test
    void operateurDesDeuxApplicationsPeutChainer() throws Exception {
        Application a1 = app("SCA-OK1");
        Application a2 = app("SCA-OK2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, payload(cible), new DroitsDeTest(contexte).utilisateur("concepteur-SCA-OK",
                "SCA-OK1:CHAINE:WRITE", "SCA-OK1:MEP:EXECUTE", "SCA-OK1:JOB:WRITE", "SCA-OK2:CHAINE:READ")).andExpect(status().isOk());
    }

    @Test
    void administrateurPeutChainerEntreApplications() throws Exception {
        Application a1 = app("SCA-AD1");
        Application a2 = app("SCA-AD2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        new DroitsDeTest(contexte).cataloguer(a1, a2); // le profil ADMIN couvre les applications du catalogue
        // administrateur initial : profil ADMIN attribué à sa première requête
        publier(parent, 0, a1, payload(cible), jwt().jwt(j -> j.subject("chef-sub").claim("preferred_username", "chef-test")
                .claim("groups", List.of("ordonnanceur")))).andExpect(status().isOk());
    }

    @Test
    void lecteurDeLaCibleNeSuffitPas() throws Exception {
        // la lecture des deux applications ne donne pas le droit de publier : CHAINE:WRITE est exigé
        Application a1 = app("SCA-RD1");
        Application a2 = app("SCA-RD2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, payload(cible), new DroitsDeTest(contexte).utilisateur("lecteur-SCA-RD",
                "SCA-RD1:CHAINE:READ", "SCA-RD2:CHAINE:READ")).andExpect(status().isForbidden());
    }

    @Test
    void creationDeJobSubChainVersUneApplicationInterditeEstRefusee() throws Exception {
        Application a1 = app("SCA-J1");
        Application a2 = app("SCA-J2");
        Chain secrete = chain(a2, "secrete");
        Chain proprietaire = chain(a1, "proprietaire");

        mvc.perform(post("/api/v1/jobs").with(concepteur("SCA-J1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("applicationId", a1.getId(), "chainId", proprietaire.getId(), "name", "sc",
                                "type", "SUB_CHAIN", "taskPayload", payload(secrete)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("introuvable ou application")));
    }

    /** Peut publier la chaîne et écrire ses jobs dans l'application, sans aucun droit ailleurs. */
    private RequestPostProcessor concepteur(String codeApp) {
        return new DroitsDeTest(contexte).utilisateur("concepteur-" + codeApp, codeApp + ":CHAINE:WRITE", codeApp + ":MEP:EXECUTE",
                codeApp + ":JOB:WRITE");
    }

    private ResultActions publier(Chain chain, long version, Application app, String payload,
                                  RequestPostProcessor jeton) throws Exception {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", "job-s");
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", payload);
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", List.of(Map.of("ref", "s", "name", "lancer", "job", Map.of("fields", champs))));
        corps.put("dependencies", List.of());
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .with(jeton)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }
}
