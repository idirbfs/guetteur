package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Jobs HTTP : rendu {{NOM}} de l'URL et du corps JSON, variable inconnue, secret masqué. */
@SpringBootTest
@AutoConfigureMockMvc
class HttpVariablesTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mockMvc;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    private HttpServer server;
    private String base;
    /** Requêtes reçues : "URI|corps". */
    private final List<String> recues = new CopyOnWriteArrayList<>();

    @BeforeEach
    void demarrer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String corps = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recues.add(exchange.getRequestURI() + "|" + corps);
            // le serveur renvoie le corps reçu (écho) : permet de vérifier le masquage des secrets
            byte[] reponse = ("echo:" + corps).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reponse.length);
            exchange.getResponseBody().write(reponse);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void arreter() {
        server.stop(0);
    }

    @Test
    void urlEtCorpsJsonRendus() throws Exception {
        String message = "il a dit \"bonjour\" \\ puis\nau revoir";
        Run run = executer("{\"url\":\"{{URL_BASE}}/hook?chaine={{CHAINE}}\",\"method\":\"POST\","
                        + "\"body\":{\"message\":\"{{MESSAGE}}\"}}",
                Map.of("URL_BASE", base, "MESSAGE", message), Map.of());

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(recues).hasSize(1);
        String[] requete = recues.get(0).split("\\|", 2);
        assertThat(requete[0]).startsWith("/hook?chaine=chaine-httpvar-");
        JsonNode corps = MAPPER.readTree(requete[1]);
        assertThat(corps.get("message").asText()).isEqualTo(message);
    }

    @Test
    void urlSimpleRendue() throws Exception {
        Run run = executer("{{URL_BASE}}/ping/{{RUN_ID}}", Map.of("URL_BASE", base), Map.of());

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(recues).containsExactly("/ping/" + run.getId() + "|");
    }

    @Test
    void variableInconnueFaitEchouerLeRunEn400() throws Exception {
        Run run = executer("{{URL_BASE}}/{{INCONNUE}}", Map.of("URL_BASE", base), Map.of());

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(run.getExitCode()).isEqualTo(400);
        assertThat(run.getDetails()).isEqualTo("Variable inconnue : INCONNUE");
        assertThat(recues).as("aucun appel ne doit partir").isEmpty();
    }

    @Test
    void secretMasqueDansLaReponseConservee() throws Exception {
        String secret = "mot\"de\"passe";
        Run run = executer("{\"url\":\"{{URL_BASE}}/login\",\"method\":\"POST\","
                        + "\"body\":{\"brut\":\"{{MDP}}\"}}",
                Map.of("URL_BASE", base), Map.of("MDP", secret));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        // l'écho contient la forme échappée JSON (mot\"de\"passe) : elle aussi doit être masquée
        assertThat(run.getDetails()).contains("***").doesNotContain("passe");
    }

    @Test
    void secretCoupeALaLimiteEstQuandMemeMasque() throws Exception {
        String secret = "SECRET-CHEVAUCHANT-0123456789";
        // réponse = "echo:" + {"p":"<remplissage><secret>"} : le secret commence 10 caractères avant
        // la limite de 8 000 caractères conservés du corps HTTP et se termine après
        String remplissage = "x".repeat(8000 - 10 - "echo:{\"p\":\"".length());
        Run run = executer("{\"url\":\"{{URL_BASE}}/long\",\"method\":\"POST\","
                        + "\"body\":{\"p\":\"" + remplissage + "{{MDP}}\"}}",
                Map.of("URL_BASE", base), Map.of("MDP", secret));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        ShellVariablesTest.assertAucunMorceauDuSecret(run.getDetails(), secret);
        assertThat(run.getDetails()).startsWith("echo:").contains("***");
    }

    private Run executer(String payload, Map<String, String> vars, Map<String, String> secrets) throws Exception {
        int n = SEQ.incrementAndGet();
        long appId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content(json(Map.of("code", "HTTPVAR" + n, "name", "Http var " + n))))
                .andExpect(status().isOk()).andReturn());
        long jobId = id(mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "httpvar-" + n, "type", "HTTP",
                        "taskPayload", payload, "timeoutSeconds", 10, "retryCount", 0))))
                .andExpect(status().isOk()).andReturn());
        long chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "chaine-httpvar-" + n))))
                .andExpect(status().isOk()).andReturn());
        for (Map.Entry<String, String> v : vars.entrySet()) {
            creerVariable(chainId, v.getKey(), v.getValue(), false);
        }
        for (Map.Entry<String, String> v : secrets.entrySet()) {
            creerVariable(chainId, v.getKey(), v.getValue(), true);
        }
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps").contentType("application/json")
                .content(json(Map.of("jobId", jobId, "name", "etape", "orderHint", 1))))
                .andExpect(status().isOk());
        long triggerId = id(mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content(json(Map.of("targetId", chainId, "scheduleType", "MANUAL", "productionDateOffset", 0))))
                .andExpect(status().isOk()).andReturn());
        long productionId = id(mockMvc.perform(post("/api/v1/triggers/" + triggerId + "/fire"))
                .andExpect(status().isOk()).andReturn());

        for (int i = 0; i < 40; i++) {
            runScheduler.advance();
            Production prod = productionRepository.findById(productionId).orElseThrow();
            if (prod.getStatus() == ProductionStatus.DONE_OK || prod.getStatus() == ProductionStatus.DONE_KO) {
                break;
            }
            Thread.sleep(250);
        }
        List<Run> runs = runRepository.findByProductionId(productionId);
        assertThat(runs).hasSize(1);
        return runs.get(0);
    }

    private void creerVariable(long chainId, String name, String value, boolean secret) throws Exception {
        mockMvc.perform(post("/api/v1/variables").contentType("application/json")
                .content(json(Map.of("scope", "CHAIN", "scopeId", chainId, "name", name,
                        "value", value, "secret", secret))))
                .andExpect(status().isOk());
    }

    private static String json(Object o) throws Exception {
        return MAPPER.writeValueAsString(o);
    }

    private static long id(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();
    }
}
