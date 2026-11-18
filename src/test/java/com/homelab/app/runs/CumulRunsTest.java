package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Cumul incrémental des runs terminés (spec page Runs §4.1). */
@SpringBootTest
class CumulRunsTest {

    @Autowired FixturesRuns fixtures;
    @Autowired CumulRuns cumul;
    @Autowired RunStateService runState;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager tm;
    @Autowired com.homelab.app.scheduler.ClockService clock;

    private final Instant debut = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);

    @BeforeEach
    void leader() {
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        // filigranes fixés dans le passé : les runs fabriqués (fin il y a 10 s) sont toujours au-delà, quel que soit l'ordre
        // des tests et l'état de la base partagée (sans cela, un premier passage poserait le filigrane à maintenant - 5 s)
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(Instant.now().minus(5, ChronoUnit.MINUTES)));
        }
    }

    /** Run terminé (statut final), durée donnée, fin enregistrée il y a {@code ilYA} secondes. */
    private Run termine(FixturesRuns.Contexte c, RunStatus statut, long dureeMs, long ilYA) {
        Run r = fixtures.run(c, RunStatus.RUNNING);
        assertThat(runState.casRun(r.getId(), RunStatus.RUNNING, statut)).isTrue();
        jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = ? where id = ?",
                Timestamp.from(debut), Timestamp.from(debut.plusMillis(dureeMs)),
                Timestamp.from(Instant.now().minusSeconds(ilYA)), r.getId());
        return r;
    }

    private Map<String, Object> ligne(String table, Long chaine, String statut) {
        return jdbc.queryForMap("select sum(nb) nb, sum(somme_duree_ms) somme, max(max_duree_ms) mx, sum(d02) d02,"
                + " sum(d03) d03, sum(d05) d05, sum(d09) d09 from " + table + " where chain_id = ? and statut = ?",
                chaine, statut);
    }

    @Test
    void cumuleLesRunsTerminesParMinuteHeureJour() {
        var c = fixtures.contexte("CUM", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 300, 10);
        termine(c, RunStatus.DONE_OK, 4_000, 10);
        termine(c, RunStatus.DONE_OK, 70_000, 10);
        termine(c, RunStatus.DONE_KO, 1_000, 10);
        // les runs démarrent il y a 1 h : filigrane des démarrages reculé (sinon dépend de l'ordre des tests)
        jdbc.update("delete from run_stat_filigrane where mesure = 'demarres'");
        jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values ('demarres', ?, 0)",
                Timestamp.from(debut.minus(1, ChronoUnit.MINUTES)));

        cumul.passer();

        for (String table : new String[]{"run_stat_minute", "run_stat_heure", "run_stat_jour"}) {
            Map<String, Object> ok = ligne(table, c.chaine().getId(), "DONE_OK");
            assertThat(((Number) ok.get("nb")).longValue()).as(table).isEqualTo(3);
            assertThat(((Number) ok.get("somme")).longValue()).as(table).isEqualTo(74_300);
            assertThat(((Number) ok.get("mx")).longValue()).as(table).isEqualTo(70_000);
            assertThat(((Number) ok.get("d02")).longValue()).as(table + " 0,3 s ≤ 0,5 s").isEqualTo(1);
            assertThat(((Number) ok.get("d05")).longValue()).as(table + " 4 s ≤ 5 s").isEqualTo(1);
            assertThat(((Number) ok.get("d09")).longValue()).as(table + " 70 s ≤ 300 s").isEqualTo(1);
            Map<String, Object> ko = ligne(table, c.chaine().getId(), "DONE_KO");
            assertThat(((Number) ko.get("nb")).longValue()).as(table).isEqualTo(1);
            assertThat(((Number) ko.get("d03")).longValue()).as(table + " 1 s ≤ 1 s").isEqualTo(1);
        }
        assertThat(((Number) ligne("run_stat_minute", c.chaine().getId(), "DEMARRE").get("nb")).longValue())
                .as("démarrages par minute").isEqualTo(4);
    }

    @Test
    void unSecondPassageNeRecompteRien() {
        var c = fixtures.contexte("CUM", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 500, 10);
        cumul.passer();
        cumul.passer();
        assertThat(((Number) ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).longValue()).isEqualTo(1);
    }

    @Test
    void ignoreLesRunsDeMoinsDe5sPuisLesCompte() {
        cumul.passer(); // historique rattrapé et filigrane posé, puis reculé pour que le run de 10 s soit au-delà
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = 0 where mesure = 'fins'",
                Timestamp.from(Instant.now().minusSeconds(60)));
        var c = fixtures.contexte("CUM", JobType.SHELL);
        Run r = termine(c, RunStatus.DONE_OK, 500, 0);
        cumul.passer();
        assertThat(ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).isNull();
        jdbc.update("update run set fin_enregistree_le = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(10)),
                r.getId());
        // le premier passage a pu avancer le filigrane sur des runs d'autres tests terminés depuis moins de 10 s : on le recule
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = 0 where mesure = 'fins'",
                Timestamp.from(Instant.now().minusSeconds(60)));
        cumul.passer();
        assertThat(((Number) ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).longValue()).isEqualTo(1);
    }

    @Test
    void rattrapeLHistoriqueAuPremierPassage() {
        jdbc.update("delete from run_stat_filigrane");
        var c = fixtures.contexte("CUM", JobType.SHELL);
        Run ancien = termine(c, RunStatus.DONE_OK, 2_000, 10);
        jdbc.update("update run set fin_enregistree_le = null where id = ?", ancien.getId());

        cumul.passer();

        assertThat(((Number) ligne("run_stat_jour", c.chaine().getId(), "DONE_OK").get("nb")).longValue()).isEqualTo(1);
    }

    @Test
    void lotsAHorodatageEgalSansPerteNiDoublon() {
        var c = fixtures.contexte("CUM", JobType.SHELL);
        Instant fin = Instant.now().minusSeconds(30);
        for (int i = 0; i < 7; i++) {
            Run r = termine(c, RunStatus.DONE_OK, 500, 30);
            jdbc.update("update run set fin_enregistree_le = ? where id = ?", Timestamp.from(fin), r.getId());
        }
        // premier passage normal : filigrane des fins posé juste avant ces runs
        cumul.passer();
        jdbc.update("delete from run_stat_heure where chain_id = ?", c.chaine().getId());
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = 0 where mesure = 'fins'",
                Timestamp.from(fin.minusSeconds(1)));

        CumulRuns petitsLots = new CumulRuns(jdbc, tm, lease, clock, 0, 3, 5000);
        assertThat(petitsLots.passer()).isGreaterThanOrEqualTo(7);
        assertThat(((Number) ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).longValue()).isEqualTo(7);
        assertThat(petitsLots.passer()).isZero();
        assertThat(((Number) ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).longValue()).isEqualTo(7);
    }

    @Test
    void seulLeLeaderCumule() {
        var c = fixtures.contexte("CUM", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 500, 10);
        jdbc.update("update scheduler_lease set holder = 'autre-instance'");

        assertThat(cumul.passer()).isZero();
        assertThat(ligne("run_stat_heure", c.chaine().getId(), "DONE_OK").get("nb")).isNull();
    }
}
