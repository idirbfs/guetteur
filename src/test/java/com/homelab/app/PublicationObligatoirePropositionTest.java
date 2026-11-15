package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Règle de production : aucune publication directe, même pour un administrateur ; une conception se propose, ses dépendances
 * externes sont vérifiées, et un titulaire de MEP (le même, s'il a le droit) la met en production.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "scheduler.publication.proposition-obligatoire=true")
class PublicationObligatoirePropositionTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;

    private Chain chaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("c-" + code);
        return chainRepository.save(c);
    }

    private Map<String, Object> conception(long version, List<Map<String, Object>> etapes) {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", etapes);
        corps.put("dependencies", List.of());
        return corps;
    }

    private Map<String, Object> etapeHttp(Chain c, String url) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", c.getApplication().getId());
        champs.put("name", "appel-" + System.nanoTime());
        champs.put("type", "HTTP");
        champs.put("taskPayload", url);
        champs.put("timeoutSeconds", 30);
        champs.put("retryCount", 0);
        champs.put("retryDelaySeconds", 0);
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", "a");
        e.put("name", "A");
        e.put("job", Map.of("fields", champs));
        return e;
    }

    private long proposer(Chain c, String etat) throws Exception {
        String r = mvc.perform(post("/api/v1/chains/" + c.getId() + "/proposals").header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"baseVersion\":0,\"comment\":\"prête\",\"state\":" + etat + "}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(r).get("id").asLong();
    }

    private ResultActions publier(Chain c, Long proposalId, Map<String, Object> corps) throws Exception {
        var req = put("/api/v1/chains/" + c.getId() + "/design").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps));
        return mvc.perform(proposalId == null ? req : req.param("proposalId", String.valueOf(proposalId)));
    }

    private int portLibre() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    @Test
    void laPublicationDirecteEstRefuseeMemePourUnAdministrateur() throws Exception {
        Chain c = chaine("POB-DIRECT");
        // sécurité coupée : l'appelant est administrateur de fait (tous les droits)
        publier(c, null, conception(0, List.of())).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("publication directe est désactivée")));
        assertThat(chainRepository.currentVersion(c.getId())).isZero();
    }

    @Test
    void moiExposeLaRegle() throws Exception {
        mvc.perform(get("/api/v1/me")).andExpect(status().isOk()).andExpect(jsonPath("$.propositionObligatoire").value(true));
    }

    @Test
    void proposerPuisVerifierPuisMettreEnProduction() throws Exception {
        Chain c = chaine("POB-VERT");
        long id = proposer(c, "{\"steps\":[],\"edges\":[],\"nextNew\":1}");
        // aucune dépendance externe : vert
        mvc.perform(post("/api/v1/proposals/" + id + "/checks").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.verificationsVertes").value(true))
                .andExpect(jsonPath("$.controles.length()").value(0)).andExpect(jsonPath("$.verifieLe").exists());
        publier(c, id, conception(0, List.of())).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice")).andExpect(jsonPath("$.status").value("PUBLISHED"));
    }

    @Test
    void unControleRougeBloqueLaMiseEnProduction() throws Exception {
        Chain c = chaine("POB-ROUGE");
        String url = "http://127.0.0.1:" + portLibre() + "/";
        Map<String, Object> etape = etapeHttp(c, url);
        String etat = json.writeValueAsString(Map.of("steps", List.of(Map.of("ref", "a", "name", "A", "job", etape.get("job"))),
                "edges", List.of(), "nextNew", 1));
        long id = proposer(c, etat);
        mvc.perform(post("/api/v1/proposals/" + id + "/checks").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.verificationsVertes").value(false))
                .andExpect(jsonPath("$.controles[0].ok").value(false)).andExpect(jsonPath("$.controles[0].type").value("HTTP"));
        publier(c, id, conception(0, List.of(etape))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("vérification(s) externe(s) en échec")));
        assertThat(chainRepository.currentVersion(c.getId())).as("rien n'est publié").isZero();
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice")).andExpect(jsonPath("$.status").value("PROPOSED"));
    }

    @Test
    void uneAdresseJoignableLaisseLaMiseEnProductionPasser() throws Exception {
        Chain c = chaine("POB-HTTP-VERT");
        com.sun.net.httpserver.HttpServer serveur = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            serveur.start();
            String url = "http://127.0.0.1:" + serveur.getAddress().getPort() + "/";
            Map<String, Object> etape = etapeHttp(c, url);
            String etat = json.writeValueAsString(Map.of("steps", List.of(Map.of("ref", "a", "name", "A", "job", etape.get("job"))),
                    "edges", List.of(), "nextNew", 1));
            long id = proposer(c, etat);
            publier(c, id, conception(0, List.of(etape))).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        } finally {
            serveur.stop(0);
        }
    }
}
