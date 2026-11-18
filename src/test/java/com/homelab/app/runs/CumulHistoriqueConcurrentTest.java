package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Deux leaders qui se chevauchent pendant le rattrapage de l'historique : le dernier lot n'est jamais recompté. */
@SpringBootTest
class CumulHistoriqueConcurrentTest {

    @Autowired FixturesRuns fixtures;
    @Autowired CumulRuns cumul;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;

    @BeforeEach
    void leader() {
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        jdbc.update("delete from run_stat_filigrane");
    }

    @Test
    void unLotHistoriqueQuiAttenduLeVerrouNeRecomptePasUnHistoriqueTermine() throws Exception {
        var c = fixtures.contexte("HIS", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.DONE_OK);
        Instant fin = Instant.now().minus(1, ChronoUnit.HOURS);
        jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = null where id = ?",
                Timestamp.from(fin.minusSeconds(1)), Timestamp.from(fin), r.getId());
        Instant t0 = Instant.now().minusSeconds(600);
        jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values ('historique', ?, 0)", Timestamp.from(t0));

        TransactionTemplate tx = new TransactionTemplate(tm);
        CountDownLatch verrouille = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            // leader A : tient le verrou de l'historique, puis crée les filigranes (historique terminé) et commite
            Future<?> a = pool.submit(() -> tx.executeWithoutResult(s -> {
                jdbc.queryForList("select mesure from run_stat_filigrane where mesure = 'historique' for update");
                verrouille.countDown();
                pause(1000);
                for (String m : new String[]{"fins", "demarres"}) {
                    jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, ?)", m,
                            Timestamp.from(t0), Long.MAX_VALUE);
                }
            }));
            verrouille.await();
            // leader B : a lu « pas de fins » puis attend le verrou
            Future<Integer> b = pool.submit(() -> tx.execute(s -> cumul.lotHistorique()));
            a.get();
            Integer lus = b.get();

            assertThat(lus).as("historique terminé par A : B ne lit plus rien").isEqualTo(-1);
            assertThat(jdbc.queryForObject("select coalesce(sum(nb), 0) from run_stat_jour where chain_id = ?", Number.class,
                    c.chaine().getId()).longValue()).as("aucun double compte").isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
