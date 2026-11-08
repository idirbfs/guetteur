package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ProductionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Pagination, filtres et résumé de GET /productions. */
@SpringBootTest
@AutoConfigureMockMvc
class ProductionPaginationTest {

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ProductionRepository productions;

    private Long appId;
    private final java.util.List<Chain> creees = new java.util.ArrayList<>();

    @AfterEach
    void nettoyer() {
        creees.forEach(c -> productions.deleteAll(productions.findByChainIdOrderByDateProductionDesc(c.getId())));
        chains.deleteAll(creees);
        applications.deleteById(appId);
    }

    private static final LocalDate BASE = LocalDate.of(2031, 1, 1);

    @BeforeEach
    void reset() {
        Application app = new Application();
        app.setCode("PAG" + System.nanoTime());
        app.setName("Pagination");
        applications.save(app);
        appId = app.getId();
        Chain chain = chain(app, "Alpha-Compta");
        Chain autre = chain(app, "Beta-Stock");
        for (int i = 0; i < 120; i++) {
            prod(chain, BASE.plusDays(i), i < 10 ? ProductionStatus.DONE_KO : ProductionStatus.DONE_OK);
        }
        prod(autre, BASE, ProductionStatus.RUNNING);
    }

    private Chain chain(Application app, String name) {
        Chain c = new Chain();
        c.setApplication(app);
        c.setName(name);
        chains.save(c);
        creees.add(c);
        return c;
    }

    private void prod(Chain c, LocalDate d, ProductionStatus st) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(d);
        p.setStatus(st);
        productions.save(p);
    }

    @Test
    void pagineEtBorneLaTaille() throws Exception {
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&size=50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(50))
                .andExpect(jsonPath("$.total").value(121))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(50));
        mockMvc.perform(get("/api/productions?applicationId="+appId+"&page=0&size=100000"))
                .andExpect(jsonPath("$.size").value(200))
                .andExpect(jsonPath("$.items.length()").value(121));
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0"))
                .andExpect(jsonPath("$.size").value(50));
    }

    @Test
    void taillesInvalides() throws Exception {
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&size=0")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&size=-1")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/productions?page=-1")).andExpect(status().isBadRequest());
    }

    @Test
    void filtreParStatutEtRecherche() throws Exception {
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&status=DONE_KO"))
                .andExpect(jsonPath("$.total").value(10));
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&q=STOCK"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].status").value("RUNNING"));
        mockMvc.perform(get("/api/v1/productions?applicationId="+appId+"&page=0&from=2031-01-01&to=2031-01-03"))
                .andExpect(jsonPath("$.total").value(4))
                .andExpect(jsonPath("$.items[0].dateProduction").value("2031-01-03"));
        // Caractères spéciaux LIKE : une chaîne dont le nom contient réellement « _ » et « % ».
        // .param() évite le double encodage de « %25 » par MockMvc.
        Chain speciale = chain(applications.findById(appId).orElseThrow(), "Gamma_50%");
        prod(speciale, BASE, ProductionStatus.DONE_OK);
        // positifs : seul le nom contenant le caractère littéral est retourné
        mockMvc.perform(get("/api/v1/productions").param("applicationId", appId.toString()).param("page", "0").param("q", "%"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].chain.name").value("Gamma_50%"));
        mockMvc.perform(get("/api/v1/productions").param("applicationId", appId.toString()).param("page", "0").param("q", "_"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].chain.name").value("Gamma_50%"));
        // négatifs : « % » et « _ » ne sont pas des jokers
        mockMvc.perform(get("/api/v1/productions").param("applicationId", appId.toString()).param("page", "0").param("q", "Alpha%Compta"))
                .andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get("/api/v1/productions").param("applicationId", appId.toString()).param("page", "0").param("q", "G_mma"))
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void sansPageAncienFormat() throws Exception {
        mockMvc.perform(get("/api/v1/productions?date=2031-01-01&chainId="+creees.get(1).getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").exists());
    }

    @Test
    void summaryCompteParStatut() throws Exception {
        mockMvc.perform(get("/api/v1/productions/summary?date=2031-01-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.DONE_KO").value(1))
                .andExpect(jsonPath("$.RUNNING").value(1))
                .andExpect(jsonPath("$.PENDING").value(0))
                .andExpect(jsonPath("$.DONE_OK").value(0))
                .andExpect(jsonPath("$.ABORTED").value(0));
    }
}
