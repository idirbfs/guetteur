package com.homelab.app;

import db.migration.V47__IndexDureesRun;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V47 (#147) : l'index (job_id, status, ended_at, id) de V7, réécrit à chaque changement de statut d'un run (271 Mo au
 * test de charge), est remplacé par un index sur job_id (jamais modifié) et un index partiel des seuls succès non forcés,
 * écrit une seule fois quand le run réussit.
 */
class IndexDureesRunPostgresTest extends AbstractPostgresTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private Boolean valide(String index) {
        List<Boolean> v = jdbc.queryForList(
                "select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = ?", Boolean.class, index);
        return v.isEmpty() ? null : v.get(0);
    }

    @Test
    void lesNouveauxIndexRemplacentLAncien() {
        assertThat(valide("idx_run_job")).isTrue();
        assertThat(valide("idx_run_duree_job")).isTrue();
        assertThat(valide("idx_run_job_status_ended")).as("ancien index supprimé").isNull();
        String def = jdbc.queryForObject("select indexdef from pg_indexes where indexname = 'idx_run_duree_job'", String.class);
        assertThat(def).contains("job_id").contains("ended_at DESC").contains("WHERE");
    }

    @Test
    void laDureePrevueSeLitParLIndexPartiel() {
        jdbc.execute("set enable_seqscan = off");
        try {
            // même prédicat que RunRepository.findRecentBornes (constantes : l'index partiel est prouvé au plan)
            String plan = String.join("\n", jdbc.queryForList("explain select r.started_at, r.ended_at from run r"
                    + " where r.job_id = 1 and r.status = 'DONE_OK' and r.forced = false and r.started_at is not null"
                    + " and r.ended_at is not null and r.ended_at > r.started_at order by r.ended_at desc, r.id desc limit 10",
                    String.class));
            assertThat(plan).contains("idx_run_duree_job");
        } finally {
            jdbc.execute("set enable_seqscan = on");
        }
    }

    @Test
    void unIndexInvalideEstRecreeEtLaMigrationEstRejouable() throws Exception {
        jdbc.update("update pg_index set indisvalid = false where indexrelid = 'idx_run_duree_job'::regclass");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            V47__IndexDureesRun.appliquer(c);
            V47__IndexDureesRun.appliquer(c); // rejouée : sans effet ni erreur
        }
        assertThat(valide("idx_run_duree_job")).isTrue();
        assertThat(valide("idx_run_job")).isTrue();
    }
}
