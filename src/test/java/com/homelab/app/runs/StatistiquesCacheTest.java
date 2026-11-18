package com.homelab.app.runs;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Cache court (2 s) des statistiques, avec un seul calcul concurrent par clé (filtres, portées de l'utilisateur). */
@SpringBootTest(properties = "scheduler.runs.stats-cache-ms=2000")
class StatistiquesCacheTest {

    @Autowired StatistiquesRuns statistiques;
    @Autowired AppAuth auth;

    private FiltresRuns filtres(String chaines) {
        Instant au = Instant.parse("2033-01-01T10:00:00Z");
        return FiltresRuns.depuis(Map.of("du", au.minusSeconds(600).toString(), "au", au.toString(), "chaines", chaines), au);
    }

    @Test
    void deuxAppelsIdentiquesProchesNeCalculentQuUneFois() {
        var acces = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        long avant = statistiques.nbCalculs();

        var a = statistiques.calculer(filtres("101"), acces);
        var b = statistiques.calculer(filtres("101"), acces);

        assertThat(statistiques.nbCalculs() - avant).isEqualTo(1);
        assertThat(b).isSameAs(a);
        statistiques.calculer(filtres("102"), acces);
        assertThat(statistiques.nbCalculs() - avant).as("autres filtres : autre clé").isEqualTo(2);
    }

    @Test
    void appelsConcurrentsUnSeulCalcul() throws Exception {
        var acces = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        long avant = statistiques.nbCalculs();
        var pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch depart = new CountDownLatch(1);
            List<Future<StatistiquesVue>> futurs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Callable<StatistiquesVue> t = () -> {
                    depart.await();
                    return statistiques.calculer(filtres("201"), acces);
                };
                futurs.add(pool.submit(t));
            }
            depart.countDown();
            for (Future<StatistiquesVue> f : futurs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(statistiques.nbCalculs() - avant).isEqualTo(1);
    }
}
