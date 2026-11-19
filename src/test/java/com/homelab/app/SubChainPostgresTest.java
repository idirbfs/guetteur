package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Sous-chaînes sur un vrai PostgreSQL (vraie sémantique des verrous de ligne) : deux publications simultanées
 * qui fermeraient ensemble un cycle sont sérialisées, et la création de la fille ne double pas une production
 * lancée en même temps par ailleurs.
 */
@AutoConfigureMockMvc
class SubChainPostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    @Test
    void deuxPublicationsSimultaneesQuiFermeraientUnCycleSontSerialisees() throws Exception {
        Application app = new Application();
        app.setCode("SCP-CYC");
        app.setName("SCP-CYC");
        app = applicationRepository.save(app);
        Chain a = chaine(app, "a");
        Chain b = chaine(app, "b");

        CountDownLatch depart = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Application appFinale = app;
        try {
            Future<Integer> versB = pool.submit(() -> publier(depart, a, appFinale, b));
            Future<Integer> versA = pool.submit(() -> publier(depart, b, appFinale, a));
            depart.countDown();
            List<Integer> codes = List.of(versB.get(30, TimeUnit.SECONDS), versA.get(30, TimeUnit.SECONDS));
            assertThat(codes).as("A -> B et B -> A : une seule publication passe").containsExactlyInAnyOrder(200, 400);
        } finally {
            pool.shutdownNow();
        }
        long etapes = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(a.getId()).size()
                + stepRepository.findByChainIdOrderByOrderHintAscNameAsc(b.getId()).size();
        assertThat(etapes).isEqualTo(1);
    }

    @Test
    void laFilleCreeeEnMemeTempsQuUnDeclencheurNEstCreeeQuUneFois() throws Exception {
        Application app = new Application();
        app.setCode("SCP-DOUBLE");
        app.setName("SCP-DOUBLE");
        app = applicationRepository.save(app);
        Chain b = chaine(app, "fille");
        com.homelab.app.domain.Job jb = new com.homelab.app.domain.Job();
        jb.setChainId(b.getId());
        jb.setName("b1");
        jb.setType(com.homelab.app.domain.JobType.SHELL);
        jb.setTaskPayload("true");
        jb = jobRepository.save(jb);
        ChainStep sb = new ChainStep();
        sb.setChain(b);
        sb.setJob(jb);
        sb.setName("b1");
        stepRepository.save(sb);
        // deux parents distincts visent la même fille, à la même date, au même instant
        Chain p1 = chaine(app, "parent-1");
        Chain p2 = chaine(app, "parent-2");
        Production pp1 = produireSousChaine(p1, app, b);
        Production pp2 = produireSousChaine(p2, app, b);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch depart = new CountDownLatch(1);
            Future<?> f1 = pool.submit(() -> { depart.await(); runScheduler.advance(); return null; });
            Future<?> f2 = pool.submit(() -> { depart.await(); runScheduler.advance(); return null; });
            depart.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(b.getId()))
                .as("unicité (chaîne, date) respectée").hasSize(1);
        long limite = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < limite && (productionRepository.findById(pp1.getId()).orElseThrow().getStatus()
                != ProductionStatus.DONE_OK || productionRepository.findById(pp2.getId()).orElseThrow().getStatus()
                != ProductionStatus.DONE_OK)) {
            runScheduler.advance();
            Thread.sleep(100);
        }
        assertThat(productionRepository.findById(pp1.getId()).orElseThrow().getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionRepository.findById(pp2.getId()).orElseThrow().getStatus()).isEqualTo(ProductionStatus.DONE_OK);
    }

    private Production produireSousChaine(Chain parent, Application app, Chain cible) {
        com.homelab.app.domain.Job j = new com.homelab.app.domain.Job();
        j.setChainId(parent.getId());
        j.setName(parent.getName() + "-sc");
        j.setType(com.homelab.app.domain.JobType.SUB_CHAIN);
        j.setTaskPayload("{\"chainId\": " + cible.getId() + "}");
        j = jobRepository.save(j);
        ChainStep s = new ChainStep();
        s.setChain(parent);
        s.setJob(j);
        s.setName("sc");
        s = stepRepository.save(s);
        Production p = new Production();
        p.setChain(parent);
        p.setDateProduction(java.time.LocalDate.of(2031, 3, 14));
        p.setStatus(ProductionStatus.PENDING);
        p = productionRepository.save(p);
        com.homelab.app.domain.Run r = new com.homelab.app.domain.Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(j);
        r.setStatus(com.homelab.app.domain.RunStatus.WAITING);
        r.setAttempt(0);
        runRepository.save(r);
        return p;
    }

    private int publier(CountDownLatch depart, Chain chain, Application app, Chain cible) throws Exception {
        depart.await();
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", "vers-" + cible.getName());
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", "{\"chainId\": " + cible.getId() + "}");
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 0);
        corps.put("steps", List.of(Map.of("ref", "s", "name", "lancer", "job", Map.of("fields", champs))));
        corps.put("dependencies", List.of());
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)))
                .andReturn().getResponse().getStatus();
    }

    private Chain chaine(Application app, String nom) {
        Chain c = new Chain();
        c.setApplication(app);
        c.setName(nom);
        return chainRepository.save(c);
    }
}
