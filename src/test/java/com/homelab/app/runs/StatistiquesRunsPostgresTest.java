package com.homelab.app.runs;

import com.homelab.app.AbstractPostgresTest;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** SQL des statistiques sur un vrai PostgreSQL : les trois tables de cumul et toutes les requêtes. */
class StatistiquesRunsPostgresTest extends AbstractPostgresTest {

    @Autowired FixturesRuns fixtures;
    @Autowired CumulRuns cumul;
    @Autowired StatistiquesRuns statistiques;
    @Autowired RunStateService runState;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppAuth auth;

    @Test
    void lesTroisTablesEtToutesLesRequetesS_executent() {
        Instant maintenant = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(maintenant.minus(2, ChronoUnit.HOURS)));
        }
        var c = fixtures.contexte("SPG", JobType.SHELL);
        for (RunStatus statut : new RunStatus[]{RunStatus.DONE_OK, RunStatus.DONE_OK, RunStatus.DONE_KO, RunStatus.SKIPPED}) {
            Run r = fixtures.run(c, RunStatus.RUNNING);
            assertThat(runState.casRun(r.getId(), RunStatus.RUNNING, statut)).isTrue();
            jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = ?, retard_ms = 120,"
                            + " instance_id = 'inst-pg' where id = ?", Timestamp.from(maintenant.minusSeconds(1800)),
                    Timestamp.from(maintenant.minusSeconds(1795)), Timestamp.from(maintenant.minusSeconds(10)), r.getId());
        }
        fixtures.run(c, RunStatus.RUNNING);
        fixtures.run(c, RunStatus.PENDING);
        cumul.passer();

        AppAuth.Acces acces = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        for (Duration periode : new Duration[]{Duration.ofHours(1), Duration.ofDays(3), Duration.ofDays(30)}) {
            Map<String, String> p = new HashMap<>();
            p.put("du", maintenant.minus(periode).toString());
            p.put("au", maintenant.toString());
            p.put("chaines", String.valueOf(c.chaine().getId()));
            p.put("types", "SHELL");
            p.put("environnements", c.environnement().getCode());
            p.put("statuts", "DONE_OK,DONE_KO,SKIPPED");
            p.put("jobs", String.valueOf(c.job().getId()));
            p.put("instances", "inst-pg");
            var vue = statistiques.calculer(FiltresRuns.depuis(p, maintenant), acces);
            assertThat(vue.indicateurs().total()).as(periode.toString()).isEqualTo(4);
            assertThat(vue.indicateurs().ok()).isEqualTo(2);
            assertThat(vue.indicateurs().retardP50Ms()).isNotNull();
            assertThat(vue.series().stream().mapToLong(s -> s.ok()).sum()).isEqualTo(2);
            assertThat(vue.repartitions().get("instance")).singleElement().satisfies(i -> assertThat(i.n()).isEqualTo(4));
            assertThat(vue.classements().get("jobsEchecs")).hasSize(1);
            assertThat(vue.classements().get("chainesEchecs")).hasSize(1);
            assertThat(vue.enCours().enCours()).isZero(); // filtre de statut : DONE_* seulement
        }
        Map<String, String> sans = new HashMap<>();
        sans.put("chaines", String.valueOf(c.chaine().getId()));
        var vue = statistiques.calculer(FiltresRuns.depuis(sans, maintenant), acces);
        assertThat(vue.pas()).isEqualTo("MINUTE");
        assertThat(vue.enCours().enAttente()).isEqualTo(1);
        assertThat(vue.enCours().enCours()).isEqualTo(1);
        assertThat(vue.enCours().plusAncienDebut()).isNull(); // run RUNNING de la fixture sans started_at
    }
}
