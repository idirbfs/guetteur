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
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.run.executors.SshExecutor;
import com.homelab.app.scheduler.secrets.EnvSecretProvider;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.shell.ProcessShellCommandFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Jobs SSH : exécution réelle contre un serveur MINA SSHD embarqué (empreinte d'hôte, variables, secrets). */
@SpringBootTest
class SshExecutorTest {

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
    private static final String MDP = "tr0p-secret";
    private static final KeyPair CLE_CLIENT = cleClient();

    private static KeyPair cleClient() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Secrets de test : mot de passe du serveur et clé privée PKCS#8 du client. */
    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            String pem = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(CLE_CLIENT.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            return new EnvSecretProvider(nom -> nom == null ? null : nom.endsWith("_ssh-mdp") ? MDP : nom.endsWith("_ssh-cle") ? pem : null);
        }
    }

    @Autowired SshExecutor executor;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;

    private SshServer serveur;
    private Environment app;
    private Production production;
    private String empreinte;

    @BeforeEach
    void preparer() throws Exception {
        serveur = SshServer.setUpDefaultServer();
        serveur.setPort(0);
        SimpleGeneratorHostKeyProvider cles = new SimpleGeneratorHostKeyProvider();
        serveur.setKeyPairProvider(cles);
        serveur.setPasswordAuthenticator((user, mdp, session) -> "scheduler".equals(user) && MDP.equals(mdp));
        serveur.setPublickeyAuthenticator((user, cle, session) ->
                "scheduler".equals(user) && cle.equals(CLE_CLIENT.getPublic()));
        serveur.setCommandFactory(ProcessShellCommandFactory.INSTANCE);
        serveur.start();
        PublicKey cleHote = cles.loadKeys(null).iterator().next().getPublic();
        empreinte = SshExecutor.empreinte(cleHote);

        int n = SEQ.incrementAndGet();
        Environment a = new Environment();
        a.setCode("SSH" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-ssh-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        connexion("srv", empreinte, "PASSWORD", "ssh-mdp");
    }

    @AfterEach
    void arreter() throws Exception {
        serveur.stop(true);
    }

    private Connexion connexion(String nom, String hostKey, String auth, String secretRef) throws Exception {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.SSH);
        c.setHost("127.0.0.1");
        c.setPort(serveur.getPort());
        c.setUsername("scheduler");
        c.setSecretRef(app.getCode() + "_" + secretRef);
        c.setOptions(MAPPER.writeValueAsString(Map.of("hostKeySha256", hostKey, "auth", auth)));
        return connexionRepository.save(c);
    }

    private Run lancer(String connexion, String commande, int timeoutSeconds) throws Exception {
        return attendre(demarrer(connexion, commande, timeoutSeconds));
    }

    private Run demarrer(String connexion, String commande, int timeoutSeconds) throws Exception {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("ssh-" + SEQ.incrementAndGet());
        job.setType(JobType.SSH);
        job.setTaskPayload(MAPPER.writeValueAsString(Map.of("connexion", connexion, "command", commande)));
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
        for (int i = 0; i < 300; i++) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            if (relu.getStatus() == RunStatus.DONE_OK || relu.getStatus() == RunStatus.DONE_KO) {
                return relu;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Le run n'a pas abouti");
    }

    private void variable(String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(production.getChain().getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        variableRepository.save(v);
    }

    @Test
    void citerProtegeLesApostrophes() {
        assertThat(SshExecutor.citer("a'b")).isEqualTo("'a'\\''b'");
        assertThat(SshExecutor.citer("x;$(y)\n")).isEqualTo("'x;$(y)\n'");
    }

    @Test
    void commandeReussie() throws Exception {
        Run r = lancer("srv", "echo bonjour", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("bonjour");
    }

    @Test
    void authentificationParCle() throws Exception {
        connexion("srv-cle", empreinte, "KEY", "ssh-cle");
        Run r = lancer("srv-cle", "echo par-cle", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("par-cle");
    }

    @Test
    void codeDeSortieNonNul() throws Exception {
        Run r = lancer("srv", "exit 3", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getExitCode()).isEqualTo(3);
    }

    @Test
    void variableVueParLeScriptSansInterpretation() throws Exception {
        variable("VALEUR", "a'b;$(echo piege)\"", false);
        Run r = lancer("srv", "printf '%s|%s' \"$VALEUR\" \"$DATE_PRODUCTION\"", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).isEqualTo("a'b;$(echo piege)\"|2026-11-09");
    }

    @Test
    void mauvaiseEmpreinteRefusee() throws Exception {
        connexion("srv-faux", "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "PASSWORD", "ssh-mdp");
        Run r = lancer("srv-faux", "echo ne-doit-pas-tourner", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Empreinte de clé d'hôte inattendue").doesNotContain("ne-doit-pas-tourner");
    }

    @Test
    void secretMasqueDansLaSortie() throws Exception {
        variable("JETON", "s3cr3t-var", true);
        Run r = lancer("srv", "echo \"jeton=$JETON\"", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("jeton=***").doesNotContain("s3cr3t-var");
    }

    @Test
    void secretRefIntrouvable() throws Exception {
        connexion("srv-sans", empreinte, "PASSWORD", "absente");
        Run r = lancer("srv-sans", "echo x", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Secret introuvable : " + app.getCode() + "_absente");
    }

    @Test
    void delaiDepasse() throws Exception {
        Run r = lancer("srv", "sleep 10", 1);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé");
    }

    @Test
    void abortPendantLAuthentificationNeLanceJamaisLaCommande() throws Exception {
        java.nio.file.Path temoin = java.nio.file.Files.createTempDirectory("ssh-abort").resolve("temoin");
        serveur.setPasswordAuthenticator((user, mdp, session) -> {
            try {
                Thread.sleep(800); // l'abort arrive pendant l'authentification
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "scheduler".equals(user) && MDP.equals(mdp);
        });
        Run r = demarrer("srv", "touch " + temoin, 20);
        Thread.sleep(300);
        executor.abort(r);
        attendre(r);
        Thread.sleep(500);
        assertThat(java.nio.file.Files.exists(temoin)).isFalse();
    }

    @Test
    void referenceDeSecretHorsDeLApplicationRefuseeAuRun() throws Exception {
        Connexion c = connexion("srv-pirate", empreinte, "PASSWORD", "ssh-mdp");
        c.setSecretRef("DB_PASSWORD");
        connexionRepository.save(c);
        Run r = lancer("srv-pirate", "echo x", 20);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Référence de secret");
    }
}
