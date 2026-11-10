package com.homelab.app.tempsreel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

/** Outbox sur un vrai PostgreSQL embarqué (types de date, identité, visibilité des lignes non commitées). */
class OutboxPostgresTest extends com.homelab.app.AbstractPostgresTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource source;
    @Autowired PlatformTransactionManager transactions;

    private ScenariosOutbox scenarios;

    @BeforeEach
    void preparer() {
        scenarios = new ScenariosOutbox(jdbc, source, transactions);
    }

    @Test
    void uneRepliqueLitCeQueLAutreEcritEtJamaisSesPropresLignes() throws Exception {
        scenarios.uneRepliqueLitCeQueLAutreEcritEtJamaisSesPropresLignes();
    }

    @Test
    void lesLignesAnterieuresALaConnexionNeSontPasRejouees() throws Exception {
        scenarios.lesLignesAnterieuresALaConnexionNeSontPasRejouees();
    }

    @Test
    void uneLigneCommiteeEnRetardEstRattrapeeUneSeuleFois() throws Exception {
        scenarios.uneLigneCommiteeEnRetardEstRattrapeeUneSeuleFois();
    }

    @Test
    void laPurgeSupprimeLesVieillesLignesEtGardeLesRecentes() {
        scenarios.laPurgeSupprimeLesVieillesLignesEtGardeLesRecentes();
    }

    @Test
    void sansClientLocalRienNEstLu() throws Exception {
        scenarios.sansClientLocalRienNEstLuEtLaConnexionSuivanteRepartDuPlusRecent();
    }

    @Test
    void uneOutboxDesactiveeNEcritRienEtNeLitRien() throws Exception {
        scenarios.uneOutboxDesactiveeNEcritRienEtNeLitRien();
    }

    @Test
    void uneBaseIndisponibleEstCompteeSansJamaisLever() {
        scenarios.uneBaseIndisponibleEstCompteeSansJamaisLever();
    }
}
