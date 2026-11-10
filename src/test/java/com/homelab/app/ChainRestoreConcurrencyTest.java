package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Deux retours arrière simultanés sur la même version courante (barrière) : exactement un passe (200), l'autre
 * reçoit 409 ; un seul instantané et une seule entrée d'audit sont créés. Rejoué plusieurs fois. Le même
 * scénario tourne sur PostgreSQL dans {@link ChainRestorePostgresTest}.
 */
class ChainRestoreConcurrencyTest extends AbstractVersionsTest {

    @Test
    void deuxRestaurationsSimultaneesUneSeuleGagne() throws Exception {
        verifier(mvc, json, applicationRepository, chainRepository, jobRepository, stepRepository,
                versionRepository, auditLogRepository, "RC-H2");
    }

    static void verifier(MockMvc mvc, ObjectMapper json, ApplicationRepository applicationRepository,
                         ChainRepository chainRepository, JobRepository jobRepository,
                         ChainStepRepository stepRepository, ChainVersionRepository versionRepository,
                         AuditLogRepository auditLogRepository, String prefixe) throws Exception {
        Application app = new Application();
        app.setCode(prefixe);
        app.setName(prefixe);
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("j");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int tour = 0; tour < 6; tour++) {
                Chain chain = new Chain();
                chain.setApplication(app);
                chain.setName("restauration-" + tour);
                chain = chainRepository.save(chain);
                // v1 : A et B ; v2 : A seule
                publier(mvc, json, chain, 0, List.of(Map.of("ref", "a", "name", "A", "job", Map.of("id", job.getId())),
                        Map.of("ref", "b", "name", "B", "job", Map.of("id", job.getId()))));
                ChainStep a = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()).get(0);
                publier(mvc, json, chain, 1, List.of(Map.of("ref", "a", "id", a.getId(), "name", "A",
                        "job", Map.of("id", job.getId()))));

                String url = "/api/v1/chains/" + chain.getId() + "/versions/1/restore";
                CyclicBarrier depart = new CyclicBarrier(2);
                List<Future<Integer>> appels = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    appels.add(pool.submit(() -> {
                        depart.await(5, TimeUnit.SECONDS);
                        return mvc.perform(post(url).contentType(MediaType.APPLICATION_JSON).content("{\"version\":2}"))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuts = new ArrayList<>();
                for (Future<Integer> appel : appels) {
                    statuts.add(appel.get(30, TimeUnit.SECONDS));
                }
                assertThat(statuts).as("tour %d", tour).containsExactlyInAnyOrder(200, 409);
                assertThat(chainRepository.currentVersion(chain.getId())).as("tour %d", tour).isEqualTo(3L);
                assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).as("tour %d", tour)
                        .hasSize(3);
                final Long chainId = chain.getId();
                assertThat(auditLogRepository.findAll().stream().filter(l -> ("chain " + chainId).equals(l.getTarget())
                        && "RESTORE_CHAIN_VERSION".equals(l.getAction())).count()).as("tour %d", tour).isEqualTo(1);
                assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chainId))
                        .as("tour %d", tour).hasSize(2);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void publier(MockMvc mvc, ObjectMapper json, Chain chain, long version,
                                List<Map<String, Object>> etapes) throws Exception {
        String corps = json.writeValueAsString(Map.of("version", version, "steps", etapes, "dependencies", List.of()));
        int statut = mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .contentType(MediaType.APPLICATION_JSON).content(corps)).andReturn().getResponse().getStatus();
        assertThat(statut).isEqualTo(200);
    }
}
