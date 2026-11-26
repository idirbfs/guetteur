package com.homelab.app.execution.archive;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** DELETE /chains/{id} voit les productions du magasin d'exécution (mode redis, magasin en mémoire). */
@AutoConfigureMockMvc
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class SuppressionApplicationRedisTest {

    private static final LocalDate JOUR = LocalDate.of(2045, 6, 1);

    @Autowired MockMvc mvc;
    @Autowired MagasinExecutions magasin;
    @Autowired FixturesArchive fixtures;
    @Autowired JdbcTemplate jdbc;

    /** Production du magasin (deux runs DONE_OK), dans l'état donné ; {@code prevueLe} non nul = anticipée. */
    private long production(FixturesArchive.Contexte c, int occurrence, ProductionStatus statut, Instant prevueLe) {
        long p = FixturesArchive.id();
        List<EtatRun> runs = List.of(
                new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL, RunStatus.DONE_OK, 1,
                        null, null, null, null, null, false, null),
                new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL, RunStatus.DONE_OK, 1,
                        null, null, null, null, null, false, null));
        magasin.creerProduction(new EtatProduction(p, c.chaine().getId(), JOUR, occurrence, statut, 1, prevueLe), runs);
        return p;
    }

    private boolean chaineExiste(long id) {
        return jdbc.queryForObject("select count(*) from chain where id = ?", Integer.class, id) > 0;
    }

    @Test
    void suppressionSansHistoriqueRefuseeSiProductionDansRedis() throws Exception {
        var c = fixtures.contexte("SUPR");
        long p = production(c, 0, ProductionStatus.DONE_OK, null);

        mvc.perform(delete("/api/v1/chains/" + c.chaine().getId()))
                .andExpect(status().isConflict())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("1 production(s) et 2 exécution(s)")));

        assertThat(chaineExiste(c.chaine().getId())).isTrue();
        assertThat(magasin.production(p)).isPresent();
    }

    @Test
    void suppressionAvecHistoriqueVideRedisEtPostgres() throws Exception {
        var c = fixtures.contexte("SUPR");
        long p1 = production(c, 0, ProductionStatus.DONE_OK, null);
        long p2 = production(c, 1, ProductionStatus.DONE_KO, null);
        long archivee = FixturesArchive.id();
        jdbc.update("insert into production (id, chain_id, date_production, occurrence, status) values (?, ?, ?, 0, 'DONE_OK')",
                archivee, c.chaine().getId(), java.sql.Date.valueOf(JOUR.plusDays(1)));

        mvc.perform(delete("/api/v1/chains/" + c.chaine().getId() + "?historique=supprimer")).andExpect(status().isOk());

        assertThat(chaineExiste(c.chaine().getId())).isFalse();
        assertThat(magasin.production(p1)).isEmpty();
        assertThat(magasin.production(p2)).isEmpty();
        assertThat(magasin.runs(p1)).isEmpty();
        assertThat(magasin.productionsDeLaChaine(c.chaine().getId())).isEmpty();
        assertThat(magasin.idProduction(c.chaine().getId(), JOUR, 0)).isEmpty();
        assertThat(magasin.nombreProductionsActives(c.chaine().getId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from production where id = ?", Integer.class, archivee)).isZero();
        assertThat(jdbc.queryForObject("select details from audit_log where action = 'DELETE_CHAIN' and target = ? "
                + "order by id desc limit 1", String.class, "chain " + c.chaine().getId()))
                .contains("3 production(s)").contains("4 run(s)");
    }

    @Test
    void productionActiveDansRedisBloque() throws Exception {
        var c = fixtures.contexte("SUPR");
        long p = production(c, 0, ProductionStatus.RUNNING, null);

        mvc.perform(delete("/api/v1/chains/" + c.chaine().getId() + "?historique=supprimer")).andExpect(status().isConflict());

        assertThat(chaineExiste(c.chaine().getId())).isTrue();
        assertThat(magasin.production(p)).isPresent();
    }

    @Test
    void anticipeeDansRedisNeBloquePas() throws Exception {
        var c = fixtures.contexte("SUPR");
        long p = production(c, 0, ProductionStatus.PENDING, Instant.now().plus(1, ChronoUnit.DAYS));

        mvc.perform(delete("/api/v1/chains/" + c.chaine().getId() + "?historique=supprimer")).andExpect(status().isOk());

        assertThat(chaineExiste(c.chaine().getId())).isFalse();
        assertThat(magasin.production(p)).isEmpty();
    }

    @Test
    void echecDeLaTransactionNePurgeRien() throws Exception {
        var c = fixtures.contexte("SUPR");
        var autre = fixtures.contexte("SUPR");
        long p = production(c, 0, ProductionStatus.DONE_OK, null);
        // une exécution d'une AUTRE application désigne un job de cette application : la suppression des jobs échoue (409)
        long pAutre = FixturesArchive.id();
        jdbc.update("insert into production (id, chain_id, date_production, occurrence, status) values (?, ?, ?, 0, 'DONE_OK')",
                pAutre, autre.chaine().getId(), java.sql.Date.valueOf(JOUR));
        jdbc.update("insert into run (id, production_id, chain_step_id, job_id, status, attempt) values (?, ?, ?, ?, 'DONE_OK', 1)",
                FixturesArchive.id(), pAutre, autre.etape().getId(), c.job().getId());

        mvc.perform(delete("/api/v1/chains/" + c.chaine().getId() + "?historique=supprimer")).andExpect(status().isConflict());

        assertThat(chaineExiste(c.chaine().getId())).isTrue();
        assertThat(magasin.production(p)).as("la purge du magasin ne part qu'après un commit").isPresent();
        assertThat(magasin.runs(p)).hasSize(2);
        assertThat(magasin.productionsDeLaChaine(c.chaine().getId())).hasSize(1);
    }
}
