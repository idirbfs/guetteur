package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.scheduler.VariableService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Déclencheur WEBHOOK : jeton, authentification, idempotence, règles, variables, rotation, audit, débit. */
class WebhookTest extends SubChainTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired org.springframework.test.web.servlet.MockMvc mockMvc;
    @Autowired VariableService variableService;
    @Autowired JobTriggerRepository triggerRepository;

    private record Hook(long chainId, long triggerId, String jeton) {
    }

    private Hook hook(Map<String, Object> extra) throws Exception {
        int n = SEQ.incrementAndGet();
        Environment app = app("HOOK" + n);
        Chain chain = chain(app, "hook-" + n);
        shell(chain, "a", "true");
        Map<String, Object> corps = new java.util.LinkedHashMap<>(Map.of("targetId", chain.getId(),
                "scheduleType", "WEBHOOK", "productionDateOffset", 0));
        corps.putAll(extra);
        MvcResult r = mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content(MAPPER.writeValueAsString(corps))).andExpect(status().isOk()).andReturn();
        JsonNode j = MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return new Hook(chain.getId(), j.get("id").asLong(), j.get("webhookJeton").asText());
    }

    private MockHttpServletRequestBuilder appel(Hook h, String jeton) {
        // une adresse par déclencheur : la limite des échecs d'authentification (par adresse) ne passe pas d'un test à l'autre
        MockHttpServletRequestBuilder b = post("/api/v1/hooks/" + h.triggerId())
                .header("X-Forwarded-For", "10.1." + (h.triggerId() / 250) + "." + (h.triggerId() % 250 + 1));
        return jeton == null ? b : b.header("X-Hook-Token", jeton);
    }

    @Test
    void creationMontreLeJetonUneFoisEtNeStockeQueSonHachage() throws Exception {
        Hook h = hook(Map.of());
        assertThat(h.jeton()).hasSizeGreaterThanOrEqualTo(40);
        String hache = triggerRepository.findById(h.triggerId()).orElseThrow().getWebhookTokenHash();
        assertThat(hache).isNotEqualTo(h.jeton()).hasSize(64);
        String lecture = mockMvc.perform(get("/api/v1/triggers/" + h.triggerId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookJetonDefini").value(true)).andReturn().getResponse().getContentAsString();
        assertThat(lecture).doesNotContain(h.jeton()).doesNotContain(hache).doesNotContain("webhookJeton\"");
    }

    @Test
    void jetonAbsentOuFauxRefuseEnUnauthorized() throws Exception {
        Hook h = hook(Map.of());
        mockMvc.perform(appel(h, null)).andExpect(status().isUnauthorized());
        mockMvc.perform(appel(h, "faux")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/hooks/999999").header("X-Hook-Token", h.jeton())).andExpect(status().isUnauthorized());
        assertThat(productionsDe(chainRepository.findById(h.chainId()).orElseThrow())).isEmpty();
    }

    @Test
    void appelValideCreeLaProductionEtLaRoutePlatExiste() throws Exception {
        Hook h = hook(Map.of());
        mockMvc.perform(appel(h, h.jeton())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.rejoue").value(false)).andExpect(jsonPath("$.productionId").isNumber());
        assertThat(productionsDe(chainRepository.findById(h.chainId()).orElseThrow())).hasSize(1);
        // la production existe déjà pour la date : 409 avec son id
        mockMvc.perform(post("/api/v1/hooks/" + h.triggerId()).header("X-Hook-Token", h.jeton()))
                .andExpect(status().isConflict());
    }

    @Test
    void idempotencyKeyRejoueLaMemeProduction() throws Exception {
        Hook h = hook(Map.of());
        MvcResult premier = mockMvc.perform(appel(h, h.jeton()).header("Idempotency-Key", "cle-1"))
                .andExpect(status().isCreated()).andReturn();
        MvcResult second = mockMvc.perform(appel(h, h.jeton()).header("Idempotency-Key", "cle-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rejoue").value(true)).andReturn();
        assertThat(MAPPER.readTree(second.getResponse().getContentAsString()).get("productionId").asLong())
                .isEqualTo(MAPPER.readTree(premier.getResponse().getContentAsString()).get("productionId").asLong());
        assertThat(productionsDe(chainRepository.findById(h.chainId()).orElseThrow())).hasSize(1);
        mockMvc.perform(appel(h, h.jeton()).header("Idempotency-Key", "cle-2")).andExpect(status().isConflict());
    }

    @Test
    void champsDuCorpsDeviennentVariablesDeLaProduction() throws Exception {
        Hook h = hook(Map.of("webhookMapping", "COMMIT=commit.sha\nBRANCHE=ref\nABSENT=nulle.part"));
        MvcResult r = mockMvc.perform(appel(h, h.jeton()).contentType("application/json")
                .content("{\"ref\":\"main\",\"commit\":{\"sha\":\"abc123\"},\"ignore\":\"x\"}"))
                .andExpect(status().isCreated()).andReturn();
        long prod = MAPPER.readTree(r.getResponse().getContentAsString()).get("productionId").asLong();
        mockMvc.perform(get("/api/v1/productions/" + prod + "/variables")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].nom").value("COMMIT")).andExpect(jsonPath("$[0].valeur").value("abc123"))
                .andExpect(jsonPath("$[0].source").value("ENTREE"))
                .andExpect(jsonPath("$[1].nom").value("BRANCHE"));
    }

    @Test
    void corpsInvalideOuTropGrosEtMappingInvalide() throws Exception {
        Hook h = hook(Map.of("webhookMapping", "A=a"));
        mockMvc.perform(appel(h, h.jeton()).contentType("application/json").content("{pas du json"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(appel(h, h.jeton()).contentType("application/json").content("x".repeat(70_000)))
                .andExpect(status().isPayloadTooLarge());
        mockMvc.perform(appel(h, h.jeton()).contentType("application/json")
                .content("{\"a\":\"" + "y".repeat(1500) + "\"}")).andExpect(status().isUnprocessableEntity());
        mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content("{\"targetId\":" + h.chainId() + ",\"scheduleType\":\"WEBHOOK\",\"webhookMapping\":\"PATH=a\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rotationInvalideLAncienJeton() throws Exception {
        Hook h = hook(Map.of());
        MvcResult r = mockMvc.perform(post("/api/v1/triggers/" + h.triggerId() + "/webhook/rotate"))
                .andExpect(status().isOk()).andReturn();
        String nouveau = MAPPER.readTree(r.getResponse().getContentAsString()).get("webhookJeton").asText();
        assertThat(nouveau).isNotEqualTo(h.jeton());
        mockMvc.perform(appel(h, h.jeton())).andExpect(status().isUnauthorized());
        mockMvc.perform(appel(h, nouveau)).andExpect(status().isCreated());
    }

    @Test
    void declencheurDesactiveOuNonWebhookRefuse() throws Exception {
        Hook h = hook(Map.of("enabled", false));
        mockMvc.perform(appel(h, h.jeton())).andExpect(status().isUnauthorized());
        long manuel = MAPPER.readTree(mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content("{\"targetId\":" + h.chainId() + ",\"scheduleType\":\"MANUAL\"}")).andReturn()
                .getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(post("/api/v1/hooks/" + manuel).header("X-Hook-Token", h.jeton())).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/triggers/" + manuel + "/webhook/rotate")).andExpect(status().isBadRequest());
    }

    @Test
    void auditSansJetonNiValeurs() throws Exception {
        Hook h = hook(Map.of("webhookMapping", "SECRET_V=mdp"));
        mockMvc.perform(appel(h, h.jeton()).header("Idempotency-Key", "k-audit").contentType("application/json")
                .content("{\"mdp\":\"valeur-sensible-42\"}")).andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/triggers/" + h.triggerId() + "/webhook/rotate")).andExpect(status().isOk());
        String audit = auditRepository.findAll().stream().filter(a -> ("chain " + h.chainId()).equals(a.getTarget()))
                .map(a -> a.getAction() + " " + a.getDetails()).reduce("", (x, y) -> x + "\n" + y);
        assertThat(audit).contains("WEBHOOK_FIRE").contains("ROTATE_WEBHOOK_TOKEN").contains("SECRET_V")
                .doesNotContain(h.jeton()).doesNotContain("valeur-sensible-42")
                .doesNotContain(triggerRepository.findById(h.triggerId()).orElseThrow().getWebhookTokenHash());
    }

    @Test
    void limiteDeDebitParDeclencheur() throws Exception {
        Hook h = hook(Map.of());
        int limite = 30;
        int refus = 0;
        for (int i = 0; i < limite + 5; i++) {
            int code = mockMvc.perform(appel(h, h.jeton()).header("Idempotency-Key", "k" + i)).andReturn()
                    .getResponse().getStatus();
            if (code == 429) {
                refus++;
            }
        }
        assertThat(refus).isEqualTo(5);
    }

    @Test
    void echecsRepetesDEuneAdresseBloquentMemeLeBonJeton() throws Exception {
        Hook h = hook(Map.of());
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(appel(h, "faux" + i)).andExpect(status().isUnauthorized());
        }
        mockMvc.perform(appel(h, h.jeton())).andExpect(status().isTooManyRequests());
        mockMvc.perform(post("/api/v1/hooks/" + h.triggerId()).header("X-Hook-Token", h.jeton())
                        .header("X-Forwarded-For", "10.200.0.1, 10.0.0.1"))
                .andExpect(status().isCreated()); // autre adresse : accepté
    }

    @Test
    void fenetreHoraireEtCalendrierRespectes() throws Exception {
        // fenêtre d'une minute à une heure improbable : l'appel est hors fenêtre
        java.time.LocalTime maintenant = java.time.LocalTime.now(java.time.ZoneId.of("Europe/Paris"));
        java.time.LocalTime debut = maintenant.plusHours(3).withNano(0);
        java.time.LocalTime fin = debut.plusMinutes(1);
        if (debut.isBefore(maintenant)) { // passage de minuit : on prend la fenêtre d'avant
            debut = maintenant.minusHours(3).withNano(0);
            fin = debut.plusMinutes(1);
        }
        Hook h = hook(Map.of("windowStartTime", debut.toString(), "windowEndTime", fin.toString()));
        mockMvc.perform(appel(h, h.jeton())).andExpect(status().isUnprocessableEntity());
    }
}
