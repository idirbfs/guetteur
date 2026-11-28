package com.homelab.app;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Pagination et filtres de GET /audit. Les entrées sont isolées par des noms d'action uniques. */
@SpringBootTest
@AutoConfigureMockMvc
class AuditPaginationTest {

    @Autowired MockMvc mockMvc;
    @Autowired AuditLogRepository audit;

    private String actionA;
    private String actionB;

    @BeforeEach
    void preparer() {
        String suffixe = String.valueOf(System.nanoTime());
        actionA = "PAGA" + suffixe;
        actionB = "PAGB" + suffixe;
        for (int i = 0; i < 60; i++) {
            audit.save(new AuditLog(actionA, "cible-" + i, "tester", "detail normal"));
        }
        audit.save(new AuditLog(actionB, "Special_100%", "tester", "Contenu SECRET"));
    }

    @Test
    void pagineLAudit() throws Exception {
        mockMvc.perform(get("/api/v1/audit?page=0&size=50&action=" + actionA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(50))
                .andExpect(jsonPath("$.total").value(60))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(50))
                .andExpect(jsonPath("$.items[0].target").value("cible-59"));
        mockMvc.perform(get("/api/v1/audit?page=1&size=50&action=" + actionA))
                .andExpect(jsonPath("$.items.length()").value(10));
        mockMvc.perform(get("/api/v1/audit?page=0&size=100000&action=" + actionA))
                .andExpect(jsonPath("$.size").value(200));
    }

    @Test
    void filtreParActionRechercheEtDates() throws Exception {
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionB))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionB + "&q=secret"))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionB + "&q=special_100"))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionB).param("q", "100%"))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionB).param("q", "special%100"))
                .andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionA).param("q", "%"))
                .andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionA + "&from=" + Instant.now().plusSeconds(3600)))
                .andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get("/api/v1/audit?page=0&action=" + actionA + "&to=" + Instant.now().plusSeconds(3600)))
                .andExpect(jsonPath("$.total").value(60));
    }

    @Test
    void tailleInvalide400() throws Exception {
        mockMvc.perform(get("/api/v1/audit?page=0&size=0")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/audit?page=0&size=-1")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/audit?page=-1")).andExpect(status().isBadRequest());
    }

    @Test
    void sansPageAncienFormat() throws Exception {
        mockMvc.perform(get("/api/v1/audit?limit=5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5));
    }
}
