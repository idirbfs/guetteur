package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.executors.SqlScriptExecutor;
import com.homelab.app.scheduler.secrets.EnvSecretProvider;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Jobs SQL_SCRIPT : exécution JDBC réelle sur une base H2 cible, liens nommés, rollback, secrets. */
@SpringBootTest
class SqlScriptExecutorTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "tr0p-secret";

    /** Fournisseur de secrets de test : références fixes (jamais l'environnement réel). */
    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(Map.of("h2pwd", SECRET)::get);
        }
    }

    @Autowired SqlScriptExecutor executor;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    private Application app;
    private Production production;
    private String url;

    @BeforeEach
    void preparer() {
        int n = SEQ.incrementAndGet();
        Application a = new Application();
        a.setCode("SQL" + n + "_" + System.nanoTime());
        a.setName("App SQL");
        app = applicationRepository.save(a);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("chaine-sql-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        url = "jdbc:h2:mem:cible" + n + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        connexion(app, "cible", "h2pwd");
    }

    private Connexion connexion(Application a, String nom, String secretRef) {
        Connexion c = new Connexion();
        c.setApplication(a);
        c.setName(nom);
        c.setType(ConnexionType.JDBC);
        c.setUsername("sa");
        c.setSecretRef(secretRef);
        c.setOptions("{\"url\":\"" + url + "\"}");
        return connexionRepository.save(c);
    }

    /** Lance un job SQL_SCRIPT avec ce payload et attend son état terminal. */
    private Run lancer(String payload) throws Exception {
        Job job = new Job();
        job.setApplication(app);
        job.setName("sql-" + SEQ.incrementAndGet());
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(30);
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);
        executor.dispatch(r);
        for (int i = 0; i < 200; i++) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            if (relu.getStatus() == RunStatus.DONE_OK || relu.getStatus() == RunStatus.DONE_KO) {
                return relu;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Le run n'a pas abouti : " + runRepository.findById(r.getId()).orElseThrow().getStatus());
    }

    private static String payload(String sql) throws Exception {
        return MAPPER.writeValueAsString(Map.of("connexion", "cible", "sql", sql));
    }

    private Connection cible() throws Exception {
        return DriverManager.getConnection(url, "sa", SECRET);
    }

    private void preparerTable(int lignes) throws Exception {
        try (Connection c = cible(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (d VARCHAR(40))");
            for (int i = 0; i < lignes; i++) {
                s.execute("INSERT INTO t VALUES ('ligne" + i + "')");
            }
        }
    }

    private int compter(String table) throws Exception {
        try (Connection c = cible(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void creeInsereEtSelectionne() throws Exception {
        Run r = lancer(payload("CREATE TABLE t (d VARCHAR(40));\nINSERT INTO t VALUES ('bonjour');\nSELECT d FROM t;"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("bonjour");
        assertThat(compter("t")).isEqualTo(1);
    }

    @Test
    void lienNommeLieAUneVariable() throws Exception {
        preparerTable(0);
        Run r = lancer(payload("INSERT INTO t VALUES (:DATE_PRODUCTION);\nSELECT d FROM t WHERE d = :DATE_PRODUCTION;"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("2026-11-09");
    }

    @Test
    void variableInconnueEchoueSansRienExecuter() throws Exception {
        preparerTable(0);
        Run r = lancer(payload("INSERT INTO t VALUES ('x');\nSELECT :INCONNUE;"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Variable inconnue : INCONNUE");
        assertThat(compter("t")).isZero();
    }

    @Test
    void erreurSqlFaitRollback() throws Exception {
        preparerTable(0);
        Run r = lancer(payload("INSERT INTO t VALUES ('a');\nINSERT INTO inexistante VALUES (1);"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(compter("t")).isZero();
    }

    @Test
    void secretAbsentDesDetails() throws Exception {
        // l'erreur H2 reprend le texte de la requête : le secret y figurerait sans masquage
        Run r = lancer(payload("SELECT '" + SECRET + "' FROM inexistante"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).doesNotContain(SECRET).contains("***");
    }

    @Test
    void secretRefIntrouvable() throws Exception {
        connexion(app, "sans-secret", "absente");
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "sans-secret", "sql", "SELECT 1")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Secret introuvable : absente");
    }

    @Test
    void payloadNonJson() throws Exception {
        Run r = lancer("SELECT 1");
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Payload SQL_SCRIPT invalide");
    }

    @Test
    void payloadSansSql() throws Exception {
        Run r = lancer("{\"connexion\":\"cible\"}");
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Payload SQL_SCRIPT invalide");
    }

    @Test
    void connexionDUneAutreApplication() throws Exception {
        Application autre = new Application();
        autre.setCode("AUTRE" + System.nanoTime());
        autre.setName("Autre");
        autre = applicationRepository.save(autre);
        connexion(autre, "etrangere", "h2pwd");
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "etrangere", "sql", "SELECT 1")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Connexion introuvable : etrangere");
    }

    @Test
    void maxRowsLimite() throws Exception {
        preparerTable(5);
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "cible", "sql", "SELECT d FROM t ORDER BY d", "maxRows", 2)));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails().strip().split("\n")).containsExactly("D", "ligne0", "ligne1");
    }
}
