package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Placement libre sur un vrai PostgreSQL (READ COMMITTED) : la contrainte de la migration V10, et deux
 * déplacements simultanés depuis la même version (un seul passe, même avec une production en cours).
 */
@AutoConfigureMockMvc
class PlacementPostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void laContrainteDeBaseRefuseDemiPositionHorsBornesEtNan() {
        ChainStep step = etape(chaine("PGP-CHECK"), "A");
        String sql = "update chain_step set pos_x = ?, pos_y = ? where id = ?";

        assertThatThrownBy(() -> jdbc.update(sql, 1.0, null, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, 100001.0, 0.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, Double.NaN, 0.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, 0.0, Double.NEGATIVE_INFINITY, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update(sql, -100000.0, 100000.0, step.getId());
        assertThat(stepRepository.findById(step.getId()).orElseThrow().getPosX()).isEqualTo(-100000.0);
    }

    @Test
    void deuxDeplacementsSimultanesDepuisLaMemeVersionUnSeulPasse() throws Exception {
        Application app = application("PGP-CONCUR");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int tour = 0; tour < 8; tour++) {
                Chain chain = new Chain();
                chain.setApplication(app);
                chain.setName("concur-" + tour);
                chain = chainRepository.save(chain);
                ChainStep a = etape(chain, "A");
                Production prod = new Production();
                prod.setChain(chain);
                prod.setDateProduction(LocalDate.now());
                prod.setStatus(ProductionStatus.RUNNING);
                productionRepository.save(prod);
                String url = "/api/v1/chains/" + chain.getId() + "/design";
                CyclicBarrier depart = new CyclicBarrier(2);
                List<Future<Integer>> appels = new ArrayList<>();
                for (int i = 1; i <= 2; i++) {
                    String corps = "{\"version\":0,\"steps\":[{\"ref\":\"a\",\"id\":" + a.getId()
                            + ",\"name\":\"A\",\"job\":{\"id\":" + a.getJob().getId() + "},\"x\":" + (i * 100)
                            + ",\"y\":" + (i * 100) + "}],\"dependencies\":[]}";
                    appels.add(pool.submit(() -> {
                        depart.await(5, TimeUnit.SECONDS);
                        return mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(corps))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuts = new ArrayList<>();
                for (Future<Integer> appel : appels) {
                    statuts.add(appel.get(30, TimeUnit.SECONDS));
                }
                assertThat(statuts).as("tour %d", tour).containsExactlyInAnyOrder(200, 409);
                Long chainId = chain.getId();
                assertThat(chainRepository.findById(chainId).orElseThrow().getVersion()).isEqualTo(1L);
                assertThat(stepRepository.findById(a.getId()).orElseThrow().getPosX()).isIn(100.0, 200.0);
                assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chainId)).isEmpty();
                assertThat(auditLogRepository.findAll().stream()
                        .filter(l -> ("chain " + chainId).equals(l.getTarget()))
                        .map(l -> l.getAction()).toList()).containsExactly("MOVE_CHAIN_STEPS");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Chain chaine(String code) {
        Chain chain = new Chain();
        chain.setApplication(application(code));
        chain.setName("chaine-" + code);
        return chainRepository.save(chain);
    }

    private ChainStep etape(Chain chain, String nom) {
        Job job = new Job();
        job.setApplication(chain.getApplication());
        job.setName("job-" + nom + "-" + chain.getId());
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        return stepRepository.save(step);
    }
}
