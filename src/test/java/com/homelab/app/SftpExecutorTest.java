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
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.SftpExecutor;
import com.homelab.app.scheduler.run.ssh.AccesSsh;
import com.homelab.app.scheduler.secrets.EnvSecretProvider;
import com.homelab.app.scheduler.secrets.SecretProvider;
import com.homelab.app.support.ServeurSftpDeTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Jobs SFTP : transferts réels contre un serveur MINA SSHD embarqué (SFTP sur répertoire temporaire). */
@SpringBootTest
class SftpExecutorTest {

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

    /** Secrets de test : mot de passe du serveur, nommé « <CODE>_ssh-mdp ». */
    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(nom -> nom != null && nom.endsWith("_ssh-mdp") ? MDP : null);
        }
    }

    @Autowired SftpExecutor executor;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired RunStateService runState;
    @Autowired VariableService variableService;
    @Autowired AccesSsh acces;
    @Value("${scheduler.sftp.local-root}") String racineConfiguree;

    @TempDir Path temp;
    private ServeurSftpDeTest serveur;
    private Path distant;
    private Path racineLocale;
    private String sousRepertoire;
    private Environment app;
    private Production production;

    @BeforeEach
    void preparer() throws Exception {
        distant = temp.resolve("distant");
        serveur = new ServeurSftpDeTest(distant, MDP);
        int n = SEQ.incrementAndGet();
        racineLocale = Files.createDirectories(Path.of(racineConfiguree));
        sousRepertoire = "sftp-" + n + "-" + System.nanoTime();
        Files.createDirectories(racineLocale.resolve(sousRepertoire));
        Environment a = new Environment();
        a.setCode("SFTP" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-sftp-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        connexion("srv", serveur.empreinte(), "ssh-mdp");
    }

    @AfterEach
    void arreter() throws Exception {
        serveur.close();
    }

    // ---- aides ----

    private SchedulerProperties executorProps() {
        SchedulerProperties props = new SchedulerProperties();
        props.getSftp().setLocalRoot(racineConfiguree);
        return props;
    }

    private Connexion connexion(String nom, String empreinte, String secretRef) throws Exception {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.SSH);
        c.setHost("127.0.0.1");
        c.setPort(serveur.port());
        c.setUsername(ServeurSftpDeTest.UTILISATEUR);
        c.setSecretRef(app.getCode() + "_" + secretRef);
        c.setOptions(MAPPER.writeValueAsString(Map.of("hostKeySha256", empreinte, "auth", "PASSWORD")));
        return connexionRepository.save(c);
    }

    /** Chemin relatif à la racine locale confinée, dans le sous-répertoire propre au test. */
    private String local(String nom) {
        return sousRepertoire + "/" + nom;
    }

    private Path localReel(String nom) {
        return racineLocale.resolve(sousRepertoire).resolve(nom);
    }

    private Map<String, Object> payload(String operation, Object... champs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connexion", "srv");
        m.put("operation", operation);
        for (int i = 0; i < champs.length; i += 2) {
            m.put((String) champs[i], champs[i + 1]);
        }
        return m;
    }

    private Run lancer(Map<String, Object> payload) throws Exception {
        return attendre(demarrer(payload, 20));
    }

    private Run demarrer(Map<String, Object> payload, int timeoutSeconds) throws Exception {
        return demarrer(executor, MAPPER.writeValueAsString(payload), timeoutSeconds);
    }

    private Run demarrer(SftpExecutor cible, String payloadJson, int timeoutSeconds) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("sftp-" + SEQ.incrementAndGet());
        job.setType(JobType.SFTP);
        job.setTaskPayload(payloadJson);
        job.setTimeoutSeconds(timeoutSeconds);
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);
        cible.dispatch(r);
        return r;
    }

    private Run attendre(Run r) throws Exception {
        for (int i = 0; i < 400; i++) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            if (relu.getStatus() == RunStatus.DONE_OK || relu.getStatus() == RunStatus.DONE_KO) {
                return relu;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Le run n'a pas abouti");
    }

    private void attendreQue(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Condition jamais satisfaite");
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

    private void ecrire(Path fichier, String contenu) throws Exception {
        Files.createDirectories(fichier.getParent());
        Files.writeString(fichier, contenu);
    }

    // ---- UPLOAD ----

    @Test
    void uploadEcritLeFichierDistantSansLaisserDePartiel() throws Exception {
        ecrire(localReel("rapport.csv"), "a;b\n1;2\n");
        Run r = lancer(payload("UPLOAD", "local", local("rapport.csv"), "remote", "/rapport.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getExitCode()).isZero();
        assertThat(r.getDetails()).contains("UPLOAD").contains("8 octet");
        assertThat(Files.readString(distant.resolve("rapport.csv"))).isEqualTo("a;b\n1;2\n");
        try (var liste = Files.list(distant)) {
            assertThat(liste.map(p -> p.getFileName().toString())).containsExactly("rapport.csv");
        }
    }

    @Test
    void uploadRefuseDEcraserParDefaut() throws Exception {
        ecrire(localReel("n.csv"), "nouveau");
        ecrire(distant.resolve("n.csv"), "ancien");
        Run r = lancer(payload("UPLOAD", "local", local("n.csv"), "remote", "/n.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("existe déjà");
        assertThat(Files.readString(distant.resolve("n.csv"))).isEqualTo("ancien");
    }

    @Test
    void uploadAvecOverwriteRemplace() throws Exception {
        ecrire(localReel("n.csv"), "nouveau");
        ecrire(distant.resolve("n.csv"), "ancien");
        Run r = lancer(payload("UPLOAD", "local", local("n.csv"), "remote", "/n.csv", "overwrite", true));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.readString(distant.resolve("n.csv"))).isEqualTo("nouveau");
    }

    @Test
    void uploadAvecOverwriteSurUnServeurProtocoleV3SupprimeEtRenomme() throws Exception {
        SftpExecutor v3 = new SftpExecutor(runState, executorProps(), variableService, acces) {
            @Override
            protected org.apache.sshd.sftp.client.SftpClient ouvrirSftp(org.apache.sshd.client.session.ClientSession s)
                    throws java.io.IOException {
                org.apache.sshd.sftp.client.SftpClient c = org.apache.sshd.sftp.client.SftpClientFactory.instance()
                        .createSftpClient(s, org.apache.sshd.sftp.client.SftpVersionSelector.fixedVersionSelector(3));
                assertThat(c.getVersion()).isEqualTo(3);
                return c;
            }
        };
        ecrire(localReel("n.csv"), "nouveau");
        ecrire(distant.resolve("n.csv"), "ancien");
        Run r = attendre(demarrer(v3, MAPPER.writeValueAsString(
                payload("UPLOAD", "local", local("n.csv"), "remote", "/n.csv", "overwrite", true)), 20));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.readString(distant.resolve("n.csv"))).isEqualTo("nouveau");
    }

    @Test
    void uploadVersUnRepertoireDistantAbsentEchoue() throws Exception {
        ecrire(localReel("n.csv"), "x");
        Run r = lancer(payload("UPLOAD", "local", local("n.csv"), "remote", "/absent/n.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(Files.exists(distant.resolve("absent"))).isFalse();
    }

    @Test
    void uploadDUnFichierLocalAbsentEchoue() throws Exception {
        Run r = lancer(payload("UPLOAD", "local", local("absent.csv"), "remote", "/x.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("introuvable");
    }

    @Test
    void uploadAuDessusDeMaxBytesRefuse() throws Exception {
        ecrire(localReel("gros.bin"), "0123456789");
        Run r = lancer(payload("UPLOAD", "local", local("gros.bin"), "remote", "/gros.bin", "maxBytes", 5));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("dépasse");
        assertThat(Files.exists(distant.resolve("gros.bin"))).isFalse();
    }

    // ---- DOWNLOAD ----

    @Test
    void downloadEcritLeFichierLocalEtCreeLesRepertoires() throws Exception {
        ecrire(distant.resolve("sortie/data.txt"), "contenu distant");
        Run r = lancer(payload("DOWNLOAD", "remote", "/sortie/data.txt", "local", local("recu/sous/data.txt")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("DOWNLOAD").contains("15 octet");
        assertThat(Files.readString(localReel("recu/sous/data.txt"))).isEqualTo("contenu distant");
        try (var liste = Files.list(localReel("recu/sous"))) {
            assertThat(liste.map(p -> p.getFileName().toString())).containsExactly("data.txt"); // pas de .part
        }
    }

    @Test
    void downloadRefuseDEcraserParDefautPuisAccepteAvecOverwrite() throws Exception {
        ecrire(distant.resolve("d.txt"), "distant");
        ecrire(localReel("d.txt"), "local");
        Run refus = lancer(payload("DOWNLOAD", "remote", "/d.txt", "local", local("d.txt")));
        assertThat(refus.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(refus.getDetails()).contains("existe déjà");
        assertThat(Files.readString(localReel("d.txt"))).isEqualTo("local");

        Run ok = lancer(payload("DOWNLOAD", "remote", "/d.txt", "local", local("d.txt"), "overwrite", true));
        assertThat(ok.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.readString(localReel("d.txt"))).isEqualTo("distant");
    }

    @Test
    void downloadDUnFichierDistantAbsentEchoue() throws Exception {
        Run r = lancer(payload("DOWNLOAD", "remote", "/absent.txt", "local", local("a.txt")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("introuvable");
        assertThat(Files.exists(localReel("a.txt"))).isFalse();
    }

    @Test
    void downloadAuDessusDeMaxBytesRefuseSansRienEcrire() throws Exception {
        ecrire(distant.resolve("gros.bin"), "0123456789");
        Run r = lancer(payload("DOWNLOAD", "remote", "/gros.bin", "local", local("gros.bin"), "maxBytes", 5));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("dépasse");
        assertThat(Files.exists(localReel("gros.bin"))).isFalse();
    }

    @Test
    void plafondGlobalDeTailleNonDepassableParLePayload() throws Exception {
        SchedulerProperties props = new SchedulerProperties();
        props.getSftp().setLocalRoot(racineConfiguree);
        props.getSftp().setMaxFileBytes(5);
        SftpExecutor borne = new SftpExecutor(runState, props, variableService, acces);
        ecrire(distant.resolve("gros.bin"), "0123456789");
        Run r = attendre(demarrer(borne, MAPPER.writeValueAsString(
                payload("DOWNLOAD", "remote", "/gros.bin", "local", local("g.bin"), "maxBytes", 1_000_000)), 20));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("dépasse");
    }

    // ---- DELETE ----

    @Test
    void deleteSupprimeLeFichier() throws Exception {
        ecrire(distant.resolve("vieux.txt"), "x");
        Run r = lancer(payload("DELETE", "remote", "/vieux.txt"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.exists(distant.resolve("vieux.txt"))).isFalse();
    }

    @Test
    void deleteAbsentEchoueSauSiIgnoreMissing() throws Exception {
        Run echec = lancer(payload("DELETE", "remote", "/absent.txt"));
        assertThat(echec.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(echec.getDetails()).contains("introuvable");
        Run ok = lancer(payload("DELETE", "remote", "/absent.txt", "ignoreMissing", true));
        assertThat(ok.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(ok.getDetails()).contains("absent");
    }

    @Test
    void deleteNeSupprimePasUnRepertoire() throws Exception {
        Files.createDirectories(distant.resolve("rep"));
        Run r = lancer(payload("DELETE", "remote", "/rep"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("répertoire");
        assertThat(Files.isDirectory(distant.resolve("rep"))).isTrue();
    }

    // ---- LIST ----

    @Test
    void listAfficheTypeTailleDateEtNomTriesParNom() throws Exception {
        ecrire(distant.resolve("in/b.csv"), "bb");
        ecrire(distant.resolve("in/a.csv"), "a");
        Files.createDirectories(distant.resolve("in/sous"));
        Run r = lancer(payload("LIST", "remote", "/in"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        String[] lignes = r.getDetails().split("\n");
        assertThat(lignes[0]).contains("/in").contains("3 entrée");
        assertThat(lignes[1]).startsWith("-").contains(" 1 ").endsWith(" a.csv");
        assertThat(lignes[2]).startsWith("-").contains(" 2 ").endsWith(" b.csv");
        assertThat(lignes[3]).startsWith("d").endsWith(" sous");
    }

    @Test
    void listFiltreParMotifEtBorneLeNombreDEntrees() throws Exception {
        for (int i = 1; i <= 5; i++) {
            ecrire(distant.resolve("in/f" + i + ".csv"), "x");
        }
        ecrire(distant.resolve("in/note.txt"), "x");
        Run filtre = lancer(payload("LIST", "remote", "/in", "pattern", "*.csv"));
        assertThat(filtre.getDetails()).contains("5 entrée").doesNotContain("note.txt");
        Run borne = lancer(payload("LIST", "remote", "/in", "pattern", "*.csv", "maxEntries", 2));
        assertThat(borne.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(borne.getDetails()).contains("f1.csv").contains("f2.csv").doesNotContain("f3.csv")
                .contains("tronquée");
    }

    @Test
    void listDUnRepertoireAbsentEchoue() throws Exception {
        Run r = lancer(payload("LIST", "remote", "/absent"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void listAssainitLesNomsEtMasqueLesSecrets() throws Exception {
        ecrire(distant.resolve(MDP + ".txt"), "x");
        Run r = lancer(payload("LIST", "remote", "/"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("***.txt").doesNotContain(MDP);
    }

    // ---- MKDIR ----

    @Test
    void mkdirCreeUnRepertoireEtRefuseUnExistant() throws Exception {
        Run ok = lancer(payload("MKDIR", "remote", "/nouveau"));
        assertThat(ok.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.isDirectory(distant.resolve("nouveau"))).isTrue();
        Run existant = lancer(payload("MKDIR", "remote", "/nouveau"));
        assertThat(existant.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(existant.getDetails()).contains("existe déjà");
    }

    @Test
    void mkdirSansParentsEchoueSiLeParentManque() throws Exception {
        Run r = lancer(payload("MKDIR", "remote", "/a/b/c"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(Files.exists(distant.resolve("a"))).isFalse();
    }

    @Test
    void mkdirParentsCreeToutEtTolereUnExistant() throws Exception {
        Run ok = lancer(payload("MKDIR", "remote", "/a/b/c", "parents", true));
        assertThat(ok.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.isDirectory(distant.resolve("a/b/c"))).isTrue();
        Run encore = lancer(payload("MKDIR", "remote", "/a/b/c", "parents", true));
        assertThat(encore.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void mkdirParentsRefuseSiUnComposantEstUnFichier() throws Exception {
        ecrire(distant.resolve("fichier"), "x");
        Run r = lancer(payload("MKDIR", "remote", "/fichier/sous", "parents", true));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("n'est pas un répertoire");
    }

    // ---- sécurité des chemins locaux ----

    @Test
    void cheminLocalAvecPointPointRefuseSansRienEnvoyer() throws Exception {
        Run r = lancer(payload("UPLOAD", "local", local("../../etc/passwd"), "remote", "/x"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("..");
        assertThat(Files.exists(distant.resolve("x"))).isFalse();
        assertThat(serveur.sessionsActives()).isZero(); // refusé avant la connexion
    }

    @Test
    void cheminLocalAbsoluHorsRacineRefuse() throws Exception {
        Run r = lancer(payload("UPLOAD", "local", "/etc/passwd", "remote", "/x"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("hors de la racine");
        assertThat(Files.exists(distant.resolve("x"))).isFalse();
    }

    @Test
    void cheminLocalAbsoluSousLaRacineAccepte() throws Exception {
        ecrire(localReel("abs.txt"), "abs");
        Run r = lancer(payload("UPLOAD", "local", localReel("abs.txt").toString(), "remote", "/abs.txt"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.readString(distant.resolve("abs.txt"))).isEqualTo("abs");
    }

    @Test
    void lienSymboliqueSortantRefuseEnUploadEtEnDownload() throws Exception {
        Path secret = temp.resolve("secret-hors-racine.txt");
        Files.writeString(secret, "interdit");
        Files.createSymbolicLink(localReel("lien.txt"), secret);
        Run upload = lancer(payload("UPLOAD", "local", local("lien.txt"), "remote", "/vole.txt"));
        assertThat(upload.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(upload.getDetails()).contains("lien symbolique");
        assertThat(Files.exists(distant.resolve("vole.txt"))).isFalse();

        ecrire(distant.resolve("d.txt"), "distant");
        Run download = lancer(payload("DOWNLOAD", "remote", "/d.txt", "local", local("lien.txt"), "overwrite", true));
        assertThat(download.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(Files.readString(secret)).isEqualTo("interdit"); // la cible du lien n'est pas écrasée
    }

    @Test
    void repertoireLienSymboliqueSortantRefusePourUnDownload() throws Exception {
        Path dehors = Files.createDirectories(temp.resolve("dehors"));
        Files.createSymbolicLink(localReel("passerelle"), dehors);
        ecrire(distant.resolve("d.txt"), "distant");
        Run r = lancer(payload("DOWNLOAD", "remote", "/d.txt", "local", local("passerelle/d.txt")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("lien symbolique");
        assertThat(Files.exists(dehors.resolve("d.txt"))).isFalse();
    }

    @Test
    void racineLocaleVideRefuseLeType() throws Exception {
        SchedulerProperties props = new SchedulerProperties(); // local-root vide
        SftpExecutor sansRacine = new SftpExecutor(runState, props, variableService, acces);
        Run r = attendre(demarrer(sansRacine, MAPPER.writeValueAsString(payload("LIST", "remote", "/")), 20));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("local-root");
        assertThat(serveur.sessionsActives()).isZero();
    }

    // ---- variables ----

    @Test
    void variablesRenduesDansLesCheminsSeulement() throws Exception {
        ecrire(localReel("a.csv"), "a");
        Run r = lancer(payload("UPLOAD", "local", local("a.csv"), "remote", "/{{DATE_PRODUCTION}}.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Files.readString(distant.resolve("2026-11-09.csv"))).isEqualTo("a");
    }

    @Test
    void variableInconnueFaitEchouerLeRunSansConnexion() throws Exception {
        Run r = lancer(payload("DELETE", "remote", "/{{INCONNUE}}.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Variable inconnue : INCONNUE");
        assertThat(serveur.sessionsActives()).isZero();
    }

    @Test
    void variableContenantPointPointRefuseeApresLeRendu() throws Exception {
        variable("CHEMIN", "../dehors", false);
        Run r = lancer(payload("UPLOAD", "local", "{{CHEMIN}}/x", "remote", "/x"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("..");
    }

    @Test
    void variableSecreteDansUnCheminMasqueeDansLaSortie() throws Exception {
        variable("JETON", "s3cr3t-var", true);
        ecrire(localReel("a.csv"), "a");
        Run r = lancer(payload("UPLOAD", "local", local("a.csv"), "remote", "/{{JETON}}.csv"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("/***.csv").doesNotContain("s3cr3t-var");
    }

    @Test
    void variablesNePassentPasDansLesChampsNonTextuels() throws Exception {
        variable("OP", "DELETE", false);
        Run r = lancer(payload("{{OP}}", "remote", "/x"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Payload SFTP invalide");
    }

    // ---- charge utile invalide ----

    @Test
    void payloadInvalideEchoueProprement() throws Exception {
        for (String mauvais : new String[]{"pas du json", "[]", "{}", "{\"connexion\":\"srv\"}",
                "{\"connexion\":\"srv\",\"operation\":\"VOLER\",\"remote\":\"/x\"}",
                "{\"connexion\":\"srv\",\"operation\":\"UPLOAD\",\"remote\":\"/x\"}",
                "{\"connexion\":\"srv\",\"operation\":\"DELETE\"}",
                "{\"connexion\":\"srv\",\"operation\":\"DELETE\",\"remote\":\"/x\",\"overwite\":true}",
                "{\"connexion\":\"srv\",\"operation\":\"DELETE\",\"remote\":\"/x\\n/y\"}",
                "{\"connexion\":\"srv\",\"operation\":\"LIST\",\"remote\":\"/\",\"pattern\":\"a/b\"}",
                "{\"connexion\":\"srv\",\"operation\":\"LIST\",\"remote\":\"/\",\"maxEntries\":0}"}) {
            Run r = attendre(demarrer(executor, mauvais, 20));
            assertThat(r.getStatus()).as(mauvais).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).as(mauvais).contains("Payload SFTP invalide");
        }
    }

    // ---- connexion et secrets ----

    @Test
    void empreinteInattendueRefusee() throws Exception {
        connexion("srv-faux", "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "ssh-mdp");
        Map<String, Object> p = payload("MKDIR", "remote", "/ne-doit-pas-exister");
        p.put("connexion", "srv-faux");
        Run r = lancer(p);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Empreinte de clé d'hôte inattendue");
        assertThat(Files.exists(distant.resolve("ne-doit-pas-exister"))).isFalse();
    }

    @Test
    void secretIntrouvable() throws Exception {
        connexion("srv-sans", serveur.empreinte(), "absente");
        Map<String, Object> p = payload("LIST", "remote", "/");
        p.put("connexion", "srv-sans");
        Run r = lancer(p);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Secret introuvable : " + app.getCode() + "_absente");
    }

    @Test
    void referenceDeSecretHorsDeLApplicationRefusee() throws Exception {
        Connexion c = connexion("srv-pirate", serveur.empreinte(), "ssh-mdp");
        c.setSecretRef("DB_PASSWORD");
        connexionRepository.save(c);
        Map<String, Object> p = payload("LIST", "remote", "/");
        p.put("connexion", "srv-pirate");
        Run r = lancer(p);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Référence de secret");
    }

    @Test
    void connexionInconnueOuDUnAutreTypeRefusee() throws Exception {
        Map<String, Object> inconnue = payload("LIST", "remote", "/");
        inconnue.put("connexion", "n-existe-pas");
        Run r1 = lancer(inconnue);
        assertThat(r1.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r1.getDetails()).contains("Connexion introuvable");

        Connexion jdbc = new Connexion();
        jdbc.setEnvironment(environnementD());
        jdbc.setName("base");
        jdbc.setType(ConnexionType.JDBC);
        jdbc.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        connexionRepository.save(jdbc);
        Map<String, Object> autre = payload("LIST", "remote", "/");
        autre.put("connexion", "base");
        Run r2 = lancer(autre);
        assertThat(r2.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r2.getDetails()).contains("n'est pas de type SSH");
    }

    @Test
    void motDePasseRefuseParLeServeurSansFuiteDuSecret() throws Exception {
        serveur.authentification((u, m) -> false);
        Run r = lancer(payload("LIST", "remote", "/"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Authentification refusée").doesNotContain(MDP);
    }

    // ---- délai global et abort ----

    @Test
    void delaiGlobalDepasseSurUnSousSystemeMuet() throws Exception {
        serveur.bloquerSftp();
        Run r = attendre(demarrer(payload("LIST", "remote", "/"), 1));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getExitCode()).isEqualTo(124);
        assertThat(r.getDetails()).contains("Délai dépassé");
        attendreQue(() -> serveur.sessionsActives() == 0); // session fermée
    }

    @Test
    void delaiGlobalDepasseSurUneAuthentificationLente() throws Exception {
        serveur.authentification((u, m) -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        });
        Run r = attendre(demarrer(payload("LIST", "remote", "/"), 1));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé");
    }

    @Test
    void abortFermeLaSessionEtLeFilSeTermine() throws Exception {
        serveur.bloquerSftp();
        Run r = demarrer(payload("LIST", "remote", "/"), 60);
        attendreQue(() -> serveur.sessionsActives() == 1 && executor.estEnCours(r.getId()));
        assertThat(executor.abort(r)).isTrue();
        attendreQue(() -> !executor.estEnCours(r.getId()) && serveur.sessionsActives() == 0);
        assertThat(executor.abort(r)).isFalse(); // plus rien à interrompre
    }

    @Test
    void abortPendantLAuthentificationNeFaitJamaisLOperation() throws Exception {
        serveur.authentification((u, m) -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        });
        Run r = demarrer(payload("MKDIR", "remote", "/ne-doit-pas-exister"), 60);
        Thread.sleep(300);
        assertThat(executor.abort(r)).isTrue();
        attendreQue(() -> !executor.estEnCours(r.getId()));
        Thread.sleep(500);
        assertThat(Files.exists(distant.resolve("ne-doit-pas-exister"))).isFalse();
        attendreQue(() -> serveur.sessionsActives() == 0);
    }
}
