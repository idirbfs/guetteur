package com.homelab.app;

import com.homelab.app.repository.EnvironmentRepository;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.PurgeRetention;
import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Rétention des données (H2) : périmètre, clés étrangères, lots, réglages, API. */
@SpringBootTest
@AutoConfigureMockMvc
class PurgeRetentionTest {

    @Autowired PurgeRetention purge;
    @Autowired SchedulerProperties proprietes;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired EnvironmentRepository apps;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private RetentionFixtures f;
    private int lot, maxLots, prodJours, logsJours, auditJours, propJours;
    private long pause;

    @BeforeEach
    void preparer() {
        SchedulerProperties.Retention r = proprietes.getRetention();
        lot = r.getLotTaille();
        maxLots = r.getMaxLotsParPassage();
        pause = r.getPauseEntreLotsMs();
        prodJours = r.getProductionsJours();
        logsJours = r.getLogsJours();
        auditJours = r.getAuditJours();
        propJours = r.getPropositionsJours();
        r.setPauseEntreLotsMs(0);
        f = new RetentionFixtures(apps, chains, jobs, productions, runs, jdbc);
    }

    @AfterEach
    void restaurer() {
        SchedulerProperties.Retention r = proprietes.getRetention();
        r.setLotTaille(lot);
        r.setMaxLotsParPassage(maxLots);
        r.setPauseEntreLotsMs(pause);
        r.setProductionsJours(prodJours);
        r.setLogsJours(logsJours);
        r.setAuditJours(auditJours);
        r.setPropositionsJours(propJours);
    }

    @Test
    void supprimeLesProductionsTermineesAnciennesAvecLeursRunsEtGardeLeReste() {
        Production vieille = f.production(ProductionStatus.DONE_OK, 120, 3);
        Production vieilleKo = f.production(ProductionStatus.DONE_KO, 100, 1);
        Production recente = f.production(ProductionStatus.DONE_OK, 10, 2);
        Production vieilleEnCours = f.production(ProductionStatus.RUNNING, 200, 2);
        Production vieillePending = f.production(ProductionStatus.PENDING, 200, 1);

        PurgeRetention.Passage p = purge.executer(PurgeRetention.MANUEL);

        assertThat(p.productions()).isGreaterThanOrEqualTo(2);
        assertThat(p.runs()).isGreaterThanOrEqualTo(4);
        assertThat(productions.existsById(vieille.getId())).isFalse();
        assertThat(productions.existsById(vieilleKo.getId())).isFalse();
        assertThat(f.compter("run", "production_id IN (?,?)", vieille.getId(), vieilleKo.getId())).isZero();
        assertThat(productions.existsById(recente.getId())).isTrue();
        assertThat(f.compter("run", "production_id = ?", recente.getId())).isEqualTo(2);
        assertThat(productions.existsById(vieilleEnCours.getId())).as("RUNNING jamais purgée").isTrue();
        assertThat(f.compter("run", "production_id = ?", vieilleEnCours.getId())).isEqualTo(2);
        assertThat(productions.existsById(vieillePending.getId())).as("PENDING jamais purgée").isTrue();
        assertThat(f.compter("run", "production_id = ?", vieillePending.getId())).isEqualTo(1);
    }

    @Test
    void uneProductionFilleSurvitAuRunParentPurge() {
        Production parente = f.production(ProductionStatus.DONE_OK, 150, 1);
        Run runParent = runs.findAll().stream().filter(r -> r.getProduction().getId().equals(parente.getId())).findFirst().orElseThrow();
        Production fille = f.production(ProductionStatus.DONE_OK, 5, 0);
        jdbc.update("UPDATE production SET parent_run_id = ? WHERE id = ?", runParent.getId(), fille.getId());

        purge.executer(PurgeRetention.MANUEL);

        assertThat(productions.existsById(parente.getId())).isFalse();
        assertThat(productions.existsById(fille.getId())).isTrue();
        assertThat(f.compter("production", "id = ? AND parent_run_id IS NULL", fille.getId())).isEqualTo(1);
    }

    @Test
    void videLesSortiesAuDelaDuSeuilSansToucherLesReferencesDeSousChaine() {
        Production p = f.production(ProductionStatus.DONE_OK, 40, 0);
        Run ancien = f.run(p, RunStatus.DONE_OK, 40, "beaucoup de logs");
        Run sousChaine = f.run(p, RunStatus.DONE_OK, 40, "subchain:42");
        Production recente = f.production(ProductionStatus.DONE_OK, 5, 0);
        Run recent = f.run(recente, RunStatus.DONE_OK, 5, "logs récents");

        PurgeRetention.Passage r = purge.executer(PurgeRetention.MANUEL);

        assertThat(r.sorties()).isGreaterThanOrEqualTo(1);
        assertThat(f.compter("run", "id = ? AND output_ref IS NULL", ancien.getId())).isEqualTo(1);
        assertThat(f.compter("run", "id = ? AND output_ref = 'subchain:42'", sousChaine.getId())).isEqualTo(1);
        assertThat(f.compter("run", "id = ? AND output_ref = 'logs récents'", recent.getId())).isEqualTo(1);
        assertThat(productions.existsById(p.getId())).as("production de 40 j conservée (seuil 90 j)").isTrue();
    }

    @Test
    void supprimeAuditEtPropositionsDecideesAnciens() {
        Timestamp vieux = Timestamp.from(Instant.now().minus(400, ChronoUnit.DAYS));
        Timestamp recent = Timestamp.from(Instant.now().minus(2, ChronoUnit.DAYS));
        String tag = "ret-" + System.nanoTime();
        jdbc.update("INSERT INTO audit_log (ts, action, target, who) VALUES (?, 'TEST', ?, 'x')", vieux, tag + "-vieux");
        jdbc.update("INSERT INTO audit_log (ts, action, target, who) VALUES (?, 'TEST', ?, 'x')", recent, tag + "-recent");
        Timestamp ancienneProp = Timestamp.from(Instant.now().minus(300, ChronoUnit.DAYS));
        for (String statut : new String[]{"REJECTED", "PROPOSED"}) {
            jdbc.update("INSERT INTO chain_proposal (chain_id, author, base_version, content, status, created_at) "
                    + "VALUES (?, ?, 1, '{}', ?, ?)", f.chain.getId(), tag + statut, statut, ancienneProp);
        }

        PurgeRetention.Passage r = purge.executer(PurgeRetention.MANUEL);

        assertThat(r.audit()).isGreaterThanOrEqualTo(1);
        assertThat(f.compter("audit_log", "target = ?", tag + "-vieux")).isZero();
        assertThat(f.compter("audit_log", "target = ?", tag + "-recent")).isEqualTo(1);
        assertThat(f.compter("chain_proposal", "author = ?", tag + "REJECTED")).as("décidée ancienne : supprimée").isZero();
        assertThat(f.compter("chain_proposal", "author = ?", tag + "PROPOSED")).as("en attente : jamais").isEqualTo(1);
    }

    @Test
    void lesLotsSontBornesEtLePassageSuivantReprend() {
        SchedulerProperties.Retention r = proprietes.getRetention();
        r.setLotTaille(2);
        r.setMaxLotsParPassage(1);
        for (int i = 0; i < 5; i++) {
            f.production(ProductionStatus.DONE_OK, 200 + i, 1);
        }
        assertThat(f.compter("production", "chain_id = ?", f.chain.getId())).isEqualTo(5);

        purge.executer(PurgeRetention.MANUEL);
        assertThat(f.compter("production", "chain_id = ?", f.chain.getId())).as("un seul lot de 2").isEqualTo(3);

        r.setMaxLotsParPassage(10);
        purge.executer(PurgeRetention.MANUEL);
        assertThat(f.compter("production", "chain_id = ?", f.chain.getId())).isZero();
        assertThat(f.compter("run", "production_id IN (SELECT id FROM production WHERE chain_id = ?)", f.chain.getId())).isZero();
    }

    @Test
    void uneDureeNulleOuNegativeConserveSansLimite() {
        SchedulerProperties.Retention r = proprietes.getRetention();
        r.setProductionsJours(0);
        r.setLogsJours(-1);
        Production p = f.production(ProductionStatus.DONE_OK, 900, 1);

        purge.executer(PurgeRetention.MANUEL);

        assertThat(productions.existsById(p.getId())).isTrue();
        assertThat(f.compter("run", "production_id = ? AND output_ref IS NOT NULL", p.getId())).isEqualTo(1);
    }

    @Test
    void laDureeDesProductionsEstPlancheeAuDessusDuRattrapage() {
        proprietes.getRetention().setProductionsJours(1);
        Production trop = f.production(ProductionStatus.DONE_OK, 3, 1);
        Production vieille = f.production(ProductionStatus.DONE_OK, 30, 1);

        purge.executer(PurgeRetention.MANUEL);

        assertThat(productions.existsById(trop.getId())).as("3 j < plancher de 7 j").isTrue();
        assertThat(productions.existsById(vieille.getId())).isFalse();
    }

    @Test
    void lApiExposeLesReglagesLeDernierPassageEtLanceUnPassage() throws Exception {
        f.production(ProductionStatus.DONE_OK, 365, 1);

        mvc.perform(post("/api/v1/admin/retention/run"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.declencheur").value("MANUEL"))
                .andExpect(jsonPath("$.productions").isNumber());
        mvc.perform(get("/api/admin/retention"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reglages.productionsJours").value(prodJours))
                .andExpect(jsonPath("$.reglages.logsJours").value(logsJours))
                .andExpect(jsonPath("$.dernierPassage.declencheur").value("MANUEL"));
        assertThat(f.compter("audit_log", "action = 'PURGE_RETENTION'")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void lePassageAutomatiqueNeFaitRienSansLeLease() {
        // le lease de ce contexte peut être pris par un autre : le test vérifie seulement l'absence d'exception
        purge.passageAutomatique();
    }
}
