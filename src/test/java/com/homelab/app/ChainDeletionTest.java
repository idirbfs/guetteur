package com.homelab.app;

import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobTriggerRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Supprimer une chaîne supprime aussi ses déclencheurs (sinon ils deviennent orphelins). */
@SpringBootTest
@AutoConfigureMockMvc
class ChainDeletionTest {

    @Autowired MockMvc mockMvc;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ChainVersionRepository versionRepository;

    @Test
    void supprimerUneChaineSupprimeSesDeclencheurs() throws Exception {
        Long appId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content("{\"code\":\"TEST-DEL-CHAIN\",\"name\":\"Suppression\"}"))
                .andExpect(status().isOk()).andReturn());
        Long chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "chaine-a-supprimer"))))
                .andExpect(status().isOk()).andReturn());
        mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content(json(Map.of("targetId", chainId, "scheduleType", "MANUAL", "productionDateOffset", 0))))
                .andExpect(status().isOk());
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chainId)).hasSize(1);

        mockMvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());

        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chainId))
                .as("les déclencheurs de la chaîne supprimée ne doivent pas survivre").isEmpty();
    }

    @Test
    void suppressionDeChaineSupprimeSesVersions() throws Exception {
        Long appId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content("{\"code\":\"TEST-DEL-VERSIONS\",\"name\":\"Suppression versions\"}"))
                .andExpect(status().isOk()).andReturn());
        Long chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "chaine-versionnee"))))
                .andExpect(status().isOk()).andReturn());
        versionRepository.save(new ChainVersion(chainId, 1L, "{}", "alice", null, "PUBLISHED", Instant.now()));
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chainId)).hasSize(1);

        mockMvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());

        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chainId))
                .as("les versions de la chaîne supprimée ne doivent pas survivre").isEmpty();
    }

    private static String json(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Long id(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("id").asLong();
    }
}
