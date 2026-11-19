package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sécurité activée : droits par section dans la publication de conception ({@code PUT /chains/{id}/design}),
 * contrôlés avant toute validation et toute écriture ; payload des jobs masqué sans {@code JOB:READ}.
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class ConceptionDroitsTest extends SubChainTestBase {

    private static final String SECRET = "curl -H 'Authorization: Bearer SECRET-PAYLOAD' https://x";

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private RequestPostProcessor utilisateur(String sujet, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(sujet, codes);
    }

    private ResultActions publier(RequestPostProcessor jeton, Chain chain, long version, Object corpsSupplement,
                                  List<Map<String, Object>> etapes, Map<String, Object> sections) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        if (etapes != null) {
            corps.put("steps", etapes);
            corps.put("dependencies", List.of());
        }
        if (sections != null) {
            corps.putAll(sections);
        }
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design").with(jeton)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)));
    }

    private long version(Chain chain) {
        return chainRepository.currentVersion(chain.getId());
    }

    @Test
    void sectionTriggersSansDroit403EtRienEcrit() throws Exception {
        Application app = app("CD-A");
        Chain chain = chain(app, "c");
        long avant = version(chain);
        RequestPostProcessor jeton = utilisateur("cd-trig", "CD-A:CHAINE:WRITE", "CD-A:MEP:EXECUTE");

        publier(jeton, chain, avant, null, null, Map.of("triggers", List.of()))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + chain.getId() + ":DECLENCHEUR:WRITE")));

        assertThat(version(chain)).isEqualTo(avant);
    }

    @Test
    void deplacementSeulAvecChaineWrite() throws Exception {
        Application app = app("CD-B");
        Chain chain = chain(app, "c");
        ChainStep s = etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        Job j = s.getJob();
        RequestPostProcessor jeton = utilisateur("cd-move", "CD-B:CHAINE:WRITE", "CD-B:MEP:EXECUTE", "CD-B:CHAINE:READ");

        // le front renvoie ce qu'il a lu : payload masqué (nul), donc job « inchangé »
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", j.getName());
        champs.put("type", j.getType().name());
        champs.put("taskPayload", null);
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "e1");
        etape.put("id", s.getId());
        etape.put("name", "e1");
        etape.put("job", Map.of("id", j.getId(), "fields", champs));
        etape.put("x", 120.0);
        etape.put("y", 80.0);

        publier(jeton, chain, version(chain), null, List.of(etape), null).andExpect(status().isOk());

        assertThat(jobRepository.findById(j.getId()).orElseThrow().getTaskPayload()).isEqualTo(SECRET);
    }

    @Test
    void sousChaineVersApplicationIllisible403() throws Exception {
        Application a = app("CD-C");
        Application b = app("CD-D");
        Chain cible = chain(b, "cible");
        Chain chain = chain(a, "parent");
        long avant = version(chain);
        RequestPostProcessor jeton = utilisateur("cd-sub", "CD-C:CHAINE:WRITE", "CD-C:MEP:EXECUTE", "CD-C:JOB:WRITE");

        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", a.getId());
        champs.put("name", "lancer");
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", payload(cible));
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "s");
        etape.put("name", "lancer");
        etape.put("job", Map.of("fields", champs));

        publier(jeton, chain, avant, null, List.of(etape), null)
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + cible.getId() + ":CHAINE:READ")));

        assertThat(version(chain)).isEqualTo(avant);
    }

    @Test
    void payloadMasqueSansJobRead() throws Exception {
        Application app = app("CD-E");
        Chain chain = chain(app, "c");
        etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        RequestPostProcessor sans = utilisateur("cd-lect", "CD-E:CHAINE:READ");
        RequestPostProcessor avec = utilisateur("cd-lect2", "CD-E:CHAINE:READ", "CD-E:JOB:READ");

        JsonNode masque = json.readTree(mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps").with(sans))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(masque.get(0).get("job").get("taskPayload").isNull()).isTrue();

        JsonNode clair = json.readTree(mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps").with(avec))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(clair.get(0).get("job").get("taskPayload").asText()).isEqualTo(SECRET);
        // le masquage ne modifie jamais la base
        assertThat(jobRepository.findAll().stream().filter(j -> JobsDeTest.applicationDe(chainRepository, j).getId().equals(app.getId()))
                .findFirst().orElseThrow().getTaskPayload()).isEqualTo(SECRET);
    }

    @Test
    void modifierUnJobSansJobWrite403EtPayloadIntact() throws Exception {
        Application app = app("CD-F");
        Chain chain = chain(app, "c");
        ChainStep s = etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        Job j = s.getJob();
        RequestPostProcessor jeton = utilisateur("cd-mod", "CD-F:CHAINE:WRITE", "CD-F:MEP:EXECUTE");

        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", "renomme");
        champs.put("type", "SHELL");
        champs.put("taskPayload", null);
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "e1");
        etape.put("id", s.getId());
        etape.put("name", "e1");
        etape.put("job", Map.of("id", j.getId(), "fields", champs));

        // payload nul (masqué) mais nom changé : c'est bien une modification, qui exige JOB:WRITE (WRITE implique READ)
        publier(jeton, chain, version(chain), null, List.of(etape), null)
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + chain.getId() + ":JOB:WRITE")));

        Job relu = jobRepository.findById(j.getId()).orElseThrow();
        assertThat(relu.getName()).isNotEqualTo("renomme");
        assertThat(relu.getTaskPayload()).isEqualTo(SECRET);
    }

    @Test
    void creerUnJobSansJobWrite403() throws Exception {
        Application app = app("CD-G");
        Chain chain = chain(app, "c");
        long avant = version(chain);
        RequestPostProcessor jeton = utilisateur("cd-cre", "CD-G:CHAINE:WRITE", "CD-G:MEP:EXECUTE");
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", "neuf");
        champs.put("type", "SHELL");
        champs.put("taskPayload", "true");
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "n");
        etape.put("name", "n");
        etape.put("job", Map.of("fields", champs));

        publier(jeton, chain, avant, null, List.of(etape), null)
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + chain.getId() + ":JOB:WRITE")));
        assertThat(version(chain)).isEqualTo(avant);
    }

    private Map<String, Object> etapeInchangee(ChainStep s, boolean avecChamps, String payload) {
        Job j = s.getJob();
        Map<String, Object> job = new LinkedHashMap<>();
        job.put("id", j.getId());
        if (avecChamps) {
            Map<String, Object> champs = new LinkedHashMap<>();
            champs.put("chainId", j.getChainId());
            champs.put("name", j.getName());
            champs.put("type", j.getType().name());
            champs.put("taskPayload", payload);
            job.put("fields", champs);
        }
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", s.getName());
        etape.put("id", s.getId());
        etape.put("name", s.getName());
        etape.put("job", job);
        etape.put("x", 10.0);
        etape.put("y", 20.0);
        return etape;
    }

    @Test
    void jobRenvoyeInchangeSansJobWrite200() throws Exception {
        Application app = app("CD-H");
        Chain chain = chain(app, "c");
        ChainStep s = etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        RequestPostProcessor jeton = utilisateur("cd-same", "CD-H:CHAINE:WRITE", "CD-H:MEP:EXECUTE");

        publier(jeton, chain, version(chain), null, List.of(etapeInchangee(s, true, SECRET)), null)
                .andExpect(status().isOk());
    }

    @Test
    void payloadNulReinjecteSansJobReadResteEnBase() throws Exception {
        Application app = app("CD-I");
        Chain chain = chain(app, "c");
        ChainStep s = etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        RequestPostProcessor jeton = utilisateur("cd-null", "CD-I:CHAINE:WRITE", "CD-I:MEP:EXECUTE");

        publier(jeton, chain, version(chain), null, List.of(etapeInchangee(s, true, null)), null)
                .andExpect(status().isOk());

        assertThat(jobRepository.findById(s.getJob().getId()).orElseThrow().getTaskPayload()).isEqualTo(SECRET);
    }

    @Test
    void sousChaineInchangeeVersApplicationIllisibleNeBloquePasUnDeplacement() throws Exception {
        Application a = app("CD-J");
        Application b = app("CD-K");
        Chain cible = chain(b, "cible");
        Chain chain = chain(a, "parent");
        ChainStep s = sub(chain, "s", cible);
        RequestPostProcessor jeton = utilisateur("cd-move-sub", "CD-J:CHAINE:WRITE", "CD-J:MEP:EXECUTE");

        // positions seules, étape SUB_CHAIN telle que publiée, cible dans une application illisible
        publier(jeton, chain, version(chain), null, List.of(etapeInchangee(s, false, null)), null)
                .andExpect(status().isOk());
        publier(jeton, chain, version(chain), null, List.of(etapeInchangee(s, true, null)), null)
                .andExpect(status().isOk());
    }

    @Test
    void payloadAbsentDesRunsSansJobRead() throws Exception {
        Application app = app("CD-L");
        Chain chain = chain(app, "c");
        etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        com.homelab.app.domain.Production p = produire(chain, DATE);
        RequestPostProcessor sans = utilisateur("cd-prod", "CD-L:PRODUCTION:READ");
        RequestPostProcessor avec = utilisateur("cd-prod2", "CD-L:PRODUCTION:READ", "CD-L:JOB:READ");

        String masque = mvc.perform(get("/api/v1/productions/" + p.getId() + "/runs").with(sans))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(masque).doesNotContain("SECRET-PAYLOAD");
        String clair = mvc.perform(get("/api/v1/productions/" + p.getId() + "/runs").with(avec))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(clair).contains("SECRET-PAYLOAD");
    }

    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;

    @Test
    void lectureMasqueeDansUneTransactionNEffacePasLePayloadEnBase() throws Exception {
        Application app = app("CD-M");
        Chain chain = chain(app, "c");
        ChainStep s = etape(chain, "e1", com.homelab.app.domain.JobType.SHELL, SECRET, 0, 60);
        utilisateur("cd-tx", "CD-M:CHAINE:READ");
        org.springframework.security.oauth2.jwt.Jwt jwt = org.springframework.security.oauth2.jwt.Jwt
                .withTokenValue("t").header("alg", "none").subject("cd-tx").build();
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt));
        try {
            transactions.executeWithoutResult(t -> {
                Job gere = jobRepository.findById(s.getJob().getId()).orElseThrow();
                try {
                    assertThat(json.writeValueAsString(gere)).doesNotContain("SECRET-PAYLOAD");
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
                assertThat(gere.getTaskPayload()).isEqualTo(SECRET);
            });
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        assertThat(jobRepository.findById(s.getJob().getId()).orElseThrow().getTaskPayload()).isEqualTo(SECRET);
    }
}
