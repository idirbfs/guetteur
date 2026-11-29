package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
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

    /** Le nom d'une connexion est unique globalement (#281) : chaque test rend la table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.AfterEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement du test (code = code de l'application de test, préfixe des secrets) : chaîne et connexions s'y résolvent. */
    private com.homelab.app.domain.Environment environnementD() {
        return environnementD(app);
    }

    private com.homelab.app.domain.Environment environnementD(Environment a) {
        return envRepoD.findByCode(a.getCode()).orElseGet(() -> envRepoD.save(new com.homelab.app.domain.Environment(a.getCode())));
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "tr0p-secret";

    /** Fournisseur de secrets de test : références fixes (jamais l'environnement réel). */
    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(nom -> nom != null && nom.endsWith("_h2pwd") ? SECRET : null);
        }
    }

    /** Fonctions appelées par les scripts de test (alias H2). */
    public static class Sondes {
        public static final AtomicInteger EVALUATIONS = new AtomicInteger();

        public static String trace(String valeur) {
            EVALUATIONS.incrementAndGet();
            return valeur;
        }
    }

    @Autowired SqlScriptExecutor executor;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    private Environment app;
    private Production production;
    private String url;

    @BeforeEach
    void preparer() {
        int n = SEQ.incrementAndGet();
        Environment a = new Environment();
        a.setCode("SQL" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-sql-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        url = "jdbc:h2:mem:cible" + n + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        connexion(app, "cible", app.getCode() + "_h2pwd");
    }

    private Connexion connexion(Environment a, String nom, String secretRef) {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(a));
        c.setName(nom);
        c.setType(ConnexionType.JDBC);
        c.setUsername("sa");
        c.setSecretRef(secretRef);
        c.setOptions("{\"url\":\"" + url + "\"}");
        return connexionRepository.save(c);
    }

    /** Lance un job SQL_SCRIPT avec ce payload et attend son état terminal. */
    private Run lancer(String payload) throws Exception {
        return attendre(demarrer(payload, 30));
    }

    private Run demarrer(String payload, int timeoutSeconds) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("sql-" + SEQ.incrementAndGet());
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(timeoutSeconds);
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);
        executor.dispatch(r);
        return r;
    }

    private Run attendre(Run r) throws Exception {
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

    private void alias() throws Exception {
        try (Connection c = cible(); Statement st = c.createStatement()) {
            st.execute("CREATE ALIAS SLEEP FOR \"java.lang.Thread.sleep(long)\"");
            st.execute("CREATE ALIAS TRACE FOR \"com.homelab.app.SqlScriptExecutorTest$Sondes.trace\"");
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
        connexion(app, "sans-secret", app.getCode() + "_absente");
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "sans-secret", "sql", "SELECT 1")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Secret introuvable : " + app.getCode() + "_absente");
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
        Environment autre = new Environment();
        autre.setCode("AUTRE" + System.nanoTime());
        autre = environmentRepository.save(autre);
        connexion(autre, "etrangere", autre.getCode() + "_h2pwd");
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

    @Test
    void abortInterrompuEtNeValidePas() throws Exception {
        preparerTable(0);
        alias();
        Run r = demarrer(payload("INSERT INTO t VALUES ('a');\nCALL SLEEP(2000);\nINSERT INTO t VALUES ('b');"), 30);
        Thread.sleep(600); // le script est dans le CALL SLEEP
        executor.abort(r);
        Run fin = attendre(r);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        Thread.sleep(2500); // laisse à un script mal annulé le temps de terminer et valider
        assertThat(compter("t")).isZero();
    }

    @Test
    void abortAvantLaConnexionLaisseLeScriptDeCote() throws Exception {
        preparerTable(0);
        Run r = demarrer(payload("INSERT INTO t VALUES ('a');"), 30);
        executor.abort(r); // posé avant ou pendant la connexion : l'insertion ne doit jamais être validée
        attendre(r);
        Thread.sleep(300);
        assertThat(compter("t")).isLessThanOrEqualTo(1);
    }

    @Test
    void delaiGlobalDuScript() throws Exception {
        preparerTable(0);
        alias();
        Run r = lancerAvecDelai(payload("INSERT INTO t VALUES ('a');\nCALL SLEEP(700);\nCALL SLEEP(700);\nINSERT INTO t VALUES ('b');"), 1);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé");
        assertThat(compter("t")).isZero();
    }

    @Test
    void maxRowsLimiteAussiLePilote() throws Exception {
        preparerTable(5);
        alias();
        Sondes.EVALUATIONS.set(0);
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "cible",
                "sql", "SELECT TRACE(d) FROM t", "maxRows", 2)));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Sondes.EVALUATIONS.get()).isLessThanOrEqualTo(2);
    }

    private Run lancerAvecDelai(String payload, int timeoutSeconds) throws Exception {
        return attendre(demarrer(payload, timeoutSeconds));
    }

    @Test
    void referenceDeSecretHorsDeLApplicationRefuseeAuRun() throws Exception {
        // connexion créée hors API (ex. import) : l'exécuteur refuse aussi, sans jamais lire le secret
        connexion(app, "pirate", "DB_PASSWORD");
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "pirate", "sql", "SELECT 1")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Référence de secret");
    }

    @Test
    void optionDePiloteDangereuseRefuseeAuRun() throws Exception {
        Connexion c = connexion(app, "dangereuse", app.getCode() + "_h2pwd");
        c.setOptions("{\"url\":\"" + url + "\",\"driverProps\":{\"allowLoadLocalInfile\":\"true\"}}");
        connexionRepository.save(c);
        Run r = lancer(MAPPER.writeValueAsString(Map.of("connexion", "dangereuse", "sql", "SELECT 1")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Option de pilote interdite");
    }
}
