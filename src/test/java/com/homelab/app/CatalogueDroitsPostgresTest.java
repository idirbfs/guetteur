package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.DroitRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Deux réplicas qui démarrent ensemble ne doivent ni échouer ni dupliquer les droits. */
class CatalogueDroitsPostgresTest extends AbstractPostgresTest {

    @Autowired CatalogueDroits catalogue;
    @Autowired DroitRepository droitRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.ChainRepository chainRepository;

    @Test
    void deuxReconciliationsConcurrentesNeDupliquentRien() throws Exception {
        Application app = new Application();
        app.setCode("CONC");
        app.setName("Concurrence");
        com.homelab.app.domain.Environment env = environmentRepository.save(new com.homelab.app.domain.Environment("CONC"));
        com.homelab.app.domain.Chain chaine = new com.homelab.app.domain.Chain();
        chaine.setApplication(applicationRepository.save(app));
        chaine.setEnvironment(env);
        chaine.setName("concurrence");
        Long idChaine = chainRepository.save(chaine).getId();

        CyclicBarrier depart = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> taches = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                taches.add(pool.submit(() -> {
                    depart.await(10, TimeUnit.SECONDS);
                    catalogue.reconcilier();
                    return null;
                }));
            }
            for (Future<?> t : taches) {
                t.get(30, TimeUnit.SECONDS); // propage toute exception
            }
        } finally {
            pool.shutdownNow();
        }

        long pourEnv = java.util.Arrays.stream(com.homelab.app.securite.TypeDroit.values())
                .filter(com.homelab.app.securite.TypeDroit::pourEnvironnement).mapToLong(t -> t.actions().size()).sum();
        long pourApp = java.util.Arrays.stream(com.homelab.app.securite.TypeDroit.values())
                .filter(com.homelab.app.securite.TypeDroit::pourApplication).mapToLong(t -> t.actions().size()).sum();
        assertThat(droitRepository.findAll().stream().filter(d -> d.getPortee().equals("ENV:CONC"))).hasSize((int) pourEnv);
        assertThat(droitRepository.findAll().stream().filter(d -> d.getPortee().equals("APP:" + idChaine))).hasSize((int) pourApp);
    }
}
