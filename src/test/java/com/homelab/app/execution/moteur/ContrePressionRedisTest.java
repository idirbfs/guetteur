package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mesures de la contre-pression (#259) sur un vrai Redis : plafonds de productions actives et de runs actifs (prêts en file),
 * hystérésis de sortie. Ignoré sans {@code -Dtest.redis.url} (la base visée est VIDÉE).
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class ContrePressionRedisTest {

    private static final Instant T = Instant.parse("2026-11-26T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_900_000L);
    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;

    private MagasinRedis magasin;
    private SchedulerProperties props;
    private SimpleMeterRegistry registry;
    private ContrePressionMoteur contrePression;

    @BeforeEach
    void init() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            connexionTest = client.connect();
        }
        connexionTest.sync().flushdb();
        magasin = new MagasinRedis(client, 0, 100);
        props = new SchedulerProperties();
        SchedulerProperties.Moteur.ContrePression cfg = props.getMoteur().getContrePression();
        cfg.setEnabled(true);
        cfg.setDureeMinimaleMs(0);
        cfg.setFenetreMs(1000);
        registry = new SimpleMeterRegistry();
        contrePression = new ContrePressionMoteur(magasin, new ObservateurRetardDemarrage(), props, registry);
    }

    @AfterEach
    void fermerMagasin() {
        magasin.fermer();
    }

    @AfterAll
    static void fermer() {
        if (connexionTest != null) {
            connexionTest.close();
            connexionTest = null;
        }
        if (client != null) {
            client.shutdown();
            client = null;
        }
    }

    /** Production active de la chaîne, avec un run WAITING ; renvoie {production, run}. */
    private long[] production(long chaine) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, chaine, LocalDate.of(2026, 11, 26), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        return new long[]{p, r};
    }

    private double jauge() {
        return registry.get("scheduler_contre_pression_active").gauge().value();
    }

    @Test
    void plafondDeProductionsActivesPuisSortieSousQuatreVingtPourcent() {
        props.getMoteur().getContrePression().setPlafondProductionsActives(5);
        for (int i = 0; i < 4; i++) {
            production(100 + i);
        }
        assertThat(contrePression.active(T)).isFalse();

        production(200);
        // mesure au plus une fois par fenêtre : rien ne change avant
        assertThat(contrePression.active(T.plusMillis(500))).isFalse();
        assertThat(contrePression.active(T.plusSeconds(1))).isTrue();
        assertThat(contrePression.etat().motif()).isEqualTo(com.homelab.app.scheduler.limites.EtatContrePression.Motif.PRODUCTIONS_ACTIVES);
        assertThat(jauge()).isEqualTo(1.0);

        magasin.supprimerProductionsDeLaChaine(200);
        assertThat(contrePression.active(T.plusSeconds(2))).isTrue(); // 4 actives = 80 % : pas encore sous la sortie
        magasin.supprimerProductionsDeLaChaine(100);
        assertThat(contrePression.active(T.plusSeconds(3))).isFalse(); // 3 actives
        assertThat(jauge()).isZero();
    }

    @Test
    void plafondDeRunsActifsCompteLesRunsPretsEnFile() {
        props.getMoteur().getContrePression().setPlafondRunsActifs(3);
        long[] a = production(300);
        long[] b = production(301);
        long[] c = production(302);
        magasin.preparer(a[0], a[1], 1, T);
        magasin.preparer(b[0], b[1], 2, T);
        assertThat(contrePression.active(T)).isFalse(); // 2 runs en file, aucun en cours

        magasin.preparer(c[0], c[1], 3, T);
        assertThat(contrePression.active(T.plusSeconds(1))).isTrue();
        assertThat(contrePression.etat().motif()).isEqualTo(com.homelab.app.scheduler.limites.EtatContrePression.Motif.RUNS_ACTIFS);
    }

    @Test
    void desactiveeAucuneMesureEtToujoursInactive() {
        props.getMoteur().getContrePression().setPlafondProductionsActives(1);
        production(400);
        props.getMoteur().getContrePression().setEnabled(false);
        assertThat(contrePression.active(T)).isFalse();
        assertThat(jauge()).isZero();
    }

    @Test
    void plafondsNulsAucuneLectureDesComptes() {
        // plafonds à 0 : seul le retard observé compte (aucun démarrage ici = 0), même avec beaucoup de productions
        for (int i = 0; i < 20; i++) {
            production(500 + i);
        }
        assertThat(contrePression.active(T)).isFalse();
    }
}
