package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Chain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API /links : validations (cycle, doublon, auto-lien), droits CHAINE sur les deux extrémités, audit. */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class LiensApplicationsApiTest extends AbstractVersionsTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.AuditLogRepository auditLogRepository;
    @Autowired com.homelab.app.repository.ChainLinkRepository linkRepository;
    @Autowired com.homelab.app.scheduler.SignalementLiensInterEnvironnements signalement;

    private static final java.util.concurrent.atomic.AtomicInteger ENV = new java.util.concurrent.atomic.AtomicInteger();

    private com.homelab.app.domain.Environment environnement() {
        return environmentRepository.save(new com.homelab.app.domain.Environment("LK-ENV-" + ENV.incrementAndGet()));
    }

    private Chain dansEnvironnement(Environment app, String nom, com.homelab.app.domain.Environment e) {
        Chain c = chaine(app, nom);
        c.setEnvironment(e);
        return chainRepository.save(c);
    }

    private RequestPostProcessor admin() {
        new DroitsDeTest(contexte).administrateur("chef-test");
        return DroitsDeTest.jeton("chef-test");
    }

    /** Droits CHAINE WRITE et READ sur ces applications seulement (portée APP:<id>). */
    private RequestPostProcessor ecrivain(Chain... chaines) {
        String[] codes = new String[chaines.length * 2];
        StringBuilder nom = new StringBuilder("ecrivain");
        for (int i = 0; i < chaines.length; i++) {
            codes[2 * i] = "APP:" + chaines[i].getId() + ":CHAINE:WRITE";
            codes[2 * i + 1] = "APP:" + chaines[i].getId() + ":CHAINE:READ";
            nom.append('-').append(chaines[i].getId());
        }
        return new DroitsDeTest(contexte).utilisateur(nom.toString(), codes);
    }

    private String corps(Chain a, Chain b, String cond) {
        return "{\"fromId\":" + a.getId() + ",\"toId\":" + b.getId() + ",\"condition\":\"" + cond + "\"}";
    }

    private JsonNode creer(RequestPostProcessor u, Chain a, Chain b, String cond) throws Exception {
        return arbre(mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON)
                .content(corps(a, b, cond))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    @Test
    void cycleDoublonEtAutoLienRefuses() throws Exception {
        Environment app = application("LK");
        Chain a = chaine(app, "a"), b = chaine(app, "b"), c = chaine(app, "c");
        RequestPostProcessor u = ecrivain(a, b, c);
        JsonNode lien = creer(u, a, b, "ON_SUCCESS");
        assertThat(lien.get("fromId").asLong()).isEqualTo(a.getId());
        assertThat(lien.get("condition").asText()).isEqualTo("ON_SUCCESS");
        creer(u, b, c, "ALWAYS");
        // doublon
        mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON).content(corps(a, b, "ALWAYS")))
                .andExpect(status().isBadRequest());
        // cycle direct et indirect
        mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON).content(corps(b, a, "ALWAYS")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON).content(corps(c, a, "ALWAYS")))
                .andExpect(status().isBadRequest());
        // auto-lien
        mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON).content(corps(a, a, "ALWAYS")))
                .andExpect(status().isBadRequest());
        // condition inconnue
        mvc.perform(post("/api/v1/links").with(u).contentType(MediaType.APPLICATION_JSON).content(corps(a, c, "PEUT_ETRE")))
                .andExpect(status().isBadRequest());
        // un lien acyclique reste possible (a -> c)
        creer(u, a, c, "ON_FAILURE");
    }

    @Test
    void ecritureExigeLesDeuxExtremites() throws Exception {
        Environment app = application("LK");
        Chain a = chaine(app, "a"), b = chaine(app, "b");
        mvc.perform(post("/api/v1/links").with(ecrivain(a)).contentType(MediaType.APPLICATION_JSON).content(corps(a, b, "ALWAYS")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/links").with(ecrivain(b)).contentType(MediaType.APPLICATION_JSON).content(corps(a, b, "ALWAYS")))
                .andExpect(status().isForbidden());
        creer(ecrivain(a, b), a, b, "ALWAYS");
    }

    @Test
    void listeFiltreeParChaineIdsEtParDroitDeLecture() throws Exception {
        Environment app = application("LK");
        Chain a = chaine(app, "a"), b = chaine(app, "b"), c = chaine(app, "c");
        RequestPostProcessor admin = ecrivain(a, b, c);
        JsonNode ab = creer(admin, a, b, "ALWAYS");
        JsonNode ac = creer(admin, a, c, "ON_SUCCESS");
        JsonNode tous = arbre(mvc.perform(get("/api/v1/links").with(admin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(ids(tous)).contains(ab.get("id").asLong(), ac.get("id").asLong());
        JsonNode filtre = arbre(mvc.perform(get("/api/v1/links").param("chainIds", a.getId() + "," + c.getId()).with(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(ids(filtre)).containsExactly(ac.get("id").asLong());
        // un lecteur de a et c seulement ne voit pas le lien a -> b
        RequestPostProcessor lecteur = new DroitsDeTest(contexte).utilisateur("lecteur-" + a.getId(),
                "APP:" + a.getId() + ":CHAINE:READ", "APP:" + c.getId() + ":CHAINE:READ");
        JsonNode vus = arbre(mvc.perform(get("/api/v1/links").with(lecteur)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(ids(vus)).contains(ac.get("id").asLong()).doesNotContain(ab.get("id").asLong());
    }

    @Test
    void modificationSuppressionEtAudit() throws Exception {
        Environment app = application("LK");
        Chain a = chaine(app, "a"), b = chaine(app, "b");
        RequestPostProcessor u = ecrivain(a, b);
        long id = creer(u, a, b, "ON_SUCCESS").get("id").asLong();
        JsonNode maj = arbre(mvc.perform(put("/api/v1/links/" + id).with(u).contentType(MediaType.APPLICATION_JSON)
                .content("{\"condition\":\"ALWAYS\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(maj.get("condition").asText()).isEqualTo("ALWAYS");
        mvc.perform(delete("/api/v1/links/" + id).with(u)).andExpect(status().isOk());
        mvc.perform(delete("/api/v1/links/" + id).with(u)).andExpect(status().isNotFound());
        assertThat(audits(b, "CREATE_CHAIN_LINK")).hasSize(1);
        assertThat(audits(b, "UPDATE_CHAIN_LINK")).hasSize(1);
        assertThat(audits(b, "DELETE_CHAIN_LINK")).hasSize(1);
        // lien supprimé : le cycle inverse redevient possible
        creer(u, b, a, "ALWAYS");
    }

    private static java.util.List<Long> ids(JsonNode tab) {
        java.util.List<Long> r = new java.util.ArrayList<>();
        tab.forEach(n -> r.add(n.get("id").asLong()));
        return r;
    }

    @Test
    void lienEntreEnvironnementsDifferentsRefuse() throws Exception {
        Environment app = application("LK");
        Chain a = dansEnvironnement(app, "a", environnement()), b = dansEnvironnement(app, "b", environnement());
        String msg = mvc.perform(post("/api/v1/links").with(ecrivain(a, b)).contentType(MediaType.APPLICATION_JSON)
                        .content(corps(a, b, "ALWAYS")))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(msg).contains("même environnement");
        // même environnement : accepté
        com.homelab.app.domain.Environment e = environnement();
        Chain c = dansEnvironnement(app, "c", e), d = dansEnvironnement(app, "d", e);
        creer(ecrivain(c, d), c, d, "ALWAYS");
    }

    @Test
    void deplacementRefuseSiLiensAvecLEnvironnementDOrigine() throws Exception {
        Environment app = application("LK");
        com.homelab.app.domain.Environment origine = environnement(), destination = environnement();
        Chain a = dansEnvironnement(app, "a", origine), b = dansEnvironnement(app, "b", origine);
        JsonNode lien = creer(ecrivain(a, b), a, b, "ALWAYS");
        RequestPostProcessor admin = admin();
        String corpsMaj = "{\"name\":\"a\",\"environmentId\":" + destination.getId() + "}";
        String msg = mvc.perform(put("/api/v1/chains/" + a.getId()).with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(corpsMaj))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(msg).contains("lien " + lien.get("id").asLong()).contains("« a » → « b »");
        assertThat(chainRepository.findById(a.getId()).orElseThrow().getEnvironmentId()).isEqualTo(origine.getId());
        // le lien supprimé, le déplacement passe
        mvc.perform(delete("/api/v1/links/" + lien.get("id").asLong()).with(ecrivain(a, b))).andExpect(status().isOk());
        mvc.perform(put("/api/v1/chains/" + a.getId()).with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(corpsMaj)).andExpect(status().isOk());
        assertThat(chainRepository.findById(a.getId()).orElseThrow().getEnvironmentId()).isEqualTo(destination.getId());
    }

    @Test
    void liensExistantsInterEnvironnementsSignalesSansEtreSupprimes() {
        Environment app = application("LK");
        Chain a = dansEnvironnement(app, "a", environnement()), b = dansEnvironnement(app, "b", environnement());
        com.homelab.app.domain.ChainLink l = linkRepository.save(
                new com.homelab.app.domain.ChainLink(a.getId(), b.getId(), com.homelab.app.domain.DependencyCondition.ALWAYS));
        int avant = signalement.signaler();
        assertThat(avant).isGreaterThanOrEqualTo(1);
        assertThat(auditLogRepository.detailsParCibleEtActions("link " + l.getId(), java.util.List.of("LIEN_INTER_ENVIRONNEMENT")))
                .hasSize(1);
        assertThat(linkRepository.findById(l.getId())).isPresent();
        signalement.signaler(); // idempotent
        assertThat(auditLogRepository.detailsParCibleEtActions("link " + l.getId(), java.util.List.of("LIEN_INTER_ENVIRONNEMENT")))
                .hasSize(1);
    }
}
