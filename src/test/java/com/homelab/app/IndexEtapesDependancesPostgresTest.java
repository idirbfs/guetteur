package com.homelab.app;

import db.migration.V46__IndexEtapesDependances;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V46 (#147) : index de lecture des étapes et des dépendances d'une chaîne. Au test de charge (~100 000 jobs), leur absence
 * faisait parcourir {@code chain_step} (107 512 lignes) et {@code chain_dependency} (149 784 lignes) en entier à chaque
 * lecture du graphe d'une chaîne : ~2,4 millions de lignes lues par seconde.
 */
class IndexEtapesDependancesPostgresTest extends AbstractPostgresTest {

    private static final List<String> INDEX = List.of("idx_chain_step_chain", "idx_chain_dependency_step",
            "idx_chain_dependency_depends_on");

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private Boolean valide(String index) {
        List<Boolean> v = jdbc.queryForList(
                "select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = ?", Boolean.class, index);
        return v.isEmpty() ? null : v.get(0);
    }

    @Test
    void lesIndexExistentApresLesMigrations() {
        INDEX.forEach(i -> assertThat(valide(i)).as(i).isTrue());
        assertThat(jdbc.queryForObject("select indexdef from pg_indexes where indexname = 'idx_chain_step_chain'", String.class))
                .contains("(chain_id)");
        assertThat(jdbc.queryForObject("select indexdef from pg_indexes where indexname = 'idx_chain_dependency_step'", String.class))
                .contains("(chain_step_id)");
        assertThat(jdbc.queryForObject("select indexdef from pg_indexes where indexname = 'idx_chain_dependency_depends_on'", String.class))
                .contains("(depends_on_step_id)");
    }

    @Test
    void lesEtapesDUneChaineSeLisentParLIndex() {
        jdbc.execute("set enable_seqscan = off"); // table presque vide en test : on force le choix du plan possible
        try {
            String plan = String.join("\n", jdbc.queryForList(
                    "explain select cs.id from chain_step cs where cs.chain_id = 1", String.class));
            assertThat(plan).contains("idx_chain_step_chain");
        } finally {
            jdbc.execute("set enable_seqscan = on");
        }
    }

    @Test
    void unIndexInvalideEstRecree() throws Exception {
        jdbc.update("update pg_index set indisvalid = false where indexrelid = 'idx_chain_step_chain'::regclass");
        assertThat(valide("idx_chain_step_chain")).isFalse();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            V46__IndexEtapesDependances.creerIndex(c);
        }

        INDEX.forEach(i -> assertThat(valide(i)).as(i).isTrue());
    }
}
