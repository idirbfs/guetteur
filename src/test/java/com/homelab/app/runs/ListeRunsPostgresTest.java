package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.AbstractPostgresTest;
import com.homelab.app.runs.ListeRuns.Tri;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** SQL de la liste sur un vrai PostgreSQL (durée par {@code extract(epoch ...)}, curseur, tous les filtres). */
class ListeRunsPostgresTest extends AbstractPostgresTest {

    private static final Instant BASE = Instant.parse("2031-05-01T10:00:00Z");

    @Autowired FixturesRuns fixtures;
    @Autowired ListeRuns liste;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppAuth auth;

    @Test
    void tousLesTrisEtFiltresS_executentEtPaginent() {
        var c = fixtures.contexte("LPG", JobType.SHELL);
        for (int i = 0; i < 7; i++) {
            Run r = fixtures.run(c, RunStatus.DONE_KO);
            jdbc.update("update run set started_at = ?, ended_at = ?, retard_ms = ?, details = 'Réconcilié 50%', exit_code = 2,"
                            + " forced = true where id = ?",
                    Timestamp.from(BASE.plusSeconds(i % 2)), Timestamp.from(BASE.plusSeconds(i % 2 + 1 + i % 3)), (long) (i % 3), r.getId());
        }
        Map<String, String> p = new HashMap<>();
        String[] kv = {"du", BASE.minusSeconds(60).toString(), "au", BASE.plusSeconds(3600).toString(),
                "chaines", String.valueOf(c.chaine().getId()), "statuts", "DONE_KO", "types", "SHELL",
                "environnements", c.environnement().getCode(), "codeSortie", "2", "tentativesMin", "1", "dureeMin", "0",
                "dureeMax", "100000", "retardMin", "0", "texte", "chaine", "detailsTexte", "50%", "forces", "true",
                "orphelins", "true"};
        for (int i = 0; i < kv.length; i += 2) {
            p.put(kv[i], kv[i + 1]);
        }
        FiltresRuns f = FiltresRuns.depuis(p, BASE);
        for (Tri tri : Tri.values()) {
            int total = 0;
            String curseur = null;
            do {
                var page = liste.lire(f, tri, 3, curseur, auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ));
                total += page.lignes().size();
                curseur = page.suivant();
            } while (curseur != null);
            assertThat(total).as(tri.name()).isEqualTo(7);
        }
    }

    @Autowired org.springframework.transaction.PlatformTransactionManager tm;

    @Test
    void leTriDebutUtiliseLIndexDeStartedAt() {
        var c = fixtures.contexte("LPX", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.DONE_OK);
        jdbc.update("update run set started_at = ?, ended_at = ? where id = ?", Timestamp.from(BASE), Timestamp.from(BASE.plusSeconds(2)), r.getId());
        FiltresRuns f = FiltresRuns.depuis(Map.of("du", BASE.minusSeconds(60).toString(), "au", BASE.plusSeconds(3600).toString()), BASE);
        var q = liste.requete(f, Tri.DEBUT, 50, null, auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ));

        // seqscan interdit : sur une petite table le planificateur le préférerait ; on vérifie que l'index PEUT servir la requête
        String plan = new org.springframework.transaction.support.TransactionTemplate(tm).execute(s -> {
            jdbc.execute("set local enable_seqscan = off");
            return String.join("\n", jdbc.queryForList("explain " + q.sql(), String.class, q.params().toArray()));
        });

        assertThat(plan).contains("idx_run_started_at");
        assertThat(plan).as("tri et période sur la colonne nue : pas de coalesce qui empêche l'index").doesNotContainIgnoringCase("coalesce(r.started_at");
    }
}
