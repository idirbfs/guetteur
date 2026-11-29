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
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.FileWatchExecutor;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier;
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

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jobs FILE_WATCH : attente d'un fichier local (racine confinée) ou distant (serveur MINA SSHD embarqué), par poll du
 * tick et non par un thread bloqué. L'horloge est contrôlée : stabilité, délai et reprise après redémarrage se jouent
 * sans attendre.
 */
@SpringBootTest
class FileWatchExecutorTest {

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

    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(nom -> nom != null && nom.endsWith("_ssh-mdp") ? MDP : null);
        }
    }

    /** Horloge réglable à la main. */
    static final class Horloge extends Clock {
        volatile Instant maintenant = Instant.now();

        void avancer(long secondes) {
            maintenant = maintenant.plusSeconds(secondes);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return maintenant;
        }
    }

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
    @Autowired RunScheduler runScheduler;
    @Autowired FileWatchExecutor executeurDuContexte;
    @Value("${scheduler.sftp.local-root}") String racineConfiguree;

    @TempDir Path temp;
    private final Horloge horloge = new Horloge();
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
        sousRepertoire = "fw-" + n + "-" + System.nanoTime();
        Files.createDirectories(racineLocale.resolve(sousRepertoire));
        Environment a = new Environment();
        a.setCode("FW" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-fw-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        connexion("srv", serveur.empreinte(), "ssh-mdp", serveur.port());
    }

    @AfterEach
    void arreter() throws Exception {
        serveur.close();
    }

    // ---- aides ----

    private SchedulerProperties props() {
        SchedulerProperties p = new SchedulerProperties();
        p.getSftp().setLocalRoot(racineConfiguree);
        p.setWorkerThreads(2);
        return p;
    }

    private FileWatchExecutor executeur(SchedulerProperties props) {
        return new FileWatchExecutor(runState, props, variableService, acces, runRepository,
                new ClockService(horloge, props));
    }

    private Connexion connexion(String nom, String empreinte, String secretRef, int port) throws Exception {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.SSH);
        c.setHost("127.0.0.1");
        c.setPort(port);
        c.setUsername(ServeurSftpDeTest.UTILISATEUR);
        c.setSecretRef(app.getCode() + "_" + secretRef);
        c.setOptions(MAPPER.writeValueAsString(Map.of("hostKeySha256", empreinte, "auth", "PASSWORD")));
        return connexionRepository.save(c);
    }

    private String local(String nom) {
        return sousRepertoire + "/" + nom;
    }

    private Path localReel(String nom) {
        return racineLocale.resolve(sousRepertoire).resolve(nom);
    }

    private Map<String, Object> payload(String mode, String chemin, Object... champs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", chemin);
        m.put("mode", mode);
        for (int i = 0; i < champs.length; i += 2) {
            m.put((String) champs[i], champs[i + 1]);
        }
        return m;
    }

    private Map<String, Object> distantPayload(String mode, String chemin, Object... champs) {
        Map<String, Object> m = payload(mode, chemin, champs);
        m.put("connexion", "srv");
        return m;
    }

    private Job job(Map<String, Object> payload, int timeoutSeconds, int retries) throws Exception {
        return job(MAPPER.writeValueAsString(payload), timeoutSeconds, retries);
    }

    private Job job(String payloadJson, int timeoutSeconds, int retries) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("fw-" + SEQ.incrementAndGet());
        job.setType(JobType.FILE_WATCH);
        job.setTaskPayload(payloadJson);
        job.setTimeoutSeconds(timeoutSeconds);
        job.setRetryCount(retries);
        return jobRepository.save(job);
    }

    private Run run(Job job, RunStatus statut, Instant demarre, String sortie) {
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.RUNNING ? 1 : 0);
        r.setScheduledAt(Instant.now());
        r.setStartedAt(demarre);
        r.setOutputRef(sortie);
        return runRepository.save(r);
    }

    /** Début de tentative à la seconde près : la base arrondit les instants, pas de comparaison à la microseconde. */
    private Instant debut() {
        return horloge.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    }

    private Run pending(Map<String, Object> payload, int timeoutSeconds) throws Exception {
        return run(job(payload, timeoutSeconds, 0), RunStatus.PENDING, null, null);
    }

    private Run pending(String payloadJson) {
        return run(job(payloadJson, 3600, 0), RunStatus.PENDING, null, null);
    }

    private Run relire(Run r) {
        return runRepository.findById(r.getId()).orElseThrow();
    }

    private void attendreFin(FileWatchExecutor exec, Run r) throws Exception {
        attendreQue(() -> !exec.estEnCours(r.getId()));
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

    /** Lance le run (PENDING -> RUNNING + premier contrôle) et attend la fin du contrôle. */
    private Run lancer(FileWatchExecutor exec, Run r) throws Exception {
        exec.dispatch(r);
        attendreFin(exec, r);
        return relire(r);
    }

    /** Un tick : poll du run tel qu'il est en base, puis attente de la fin du contrôle éventuel. */
    private Run tick(FileWatchExecutor exec, Run r) throws Exception {
        exec.poll(relire(r));
        attendreFin(exec, r);
        return relire(r);
    }

    private void ecrire(Path fichier, String contenu) throws Exception {
        Files.createDirectories(fichier.getParent());
        Files.writeString(fichier, contenu);
    }

    private void variable(String nom, String valeur) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(production.getChain().getId());
        v.setName(nom);
        v.setValue(valeur);
        variableRepository.save(v);
    }

    // ---- surveillance locale : apparition ----

    @Test
    void fichierDejaPresentConcluAuPremierControle() throws Exception {
        ecrire(localReel("a.csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("a.csv")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getExitCode()).isZero();
        assertThat(r.getDetails()).contains("a.csv");
        assertThat(r.getOutputRef()).isEqualTo("file-watch");
    }

    @Test
    void modeParDefautEstLApparition() throws Exception {
        ecrire(localReel("a.csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending("{\"path\":\"" + local("a.csv") + "\"}"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void attenteSansThreadBloque() throws Exception {
        SchedulerProperties p = props();
        p.setWorkerThreads(1); // un seul thread : une attente bloquante figerait les suivantes
        FileWatchExecutor exec = executeur(p);
        java.util.List<Run> runs = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            runs.add(lancer(exec, pending(payload("APPEARS", local("absent-" + i + ".csv")), 3600)));
        }
        for (Run r : runs) {
            assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
            assertThat(r.getDetails()).contains("En attente");
            assertThat(exec.estEnCours(r.getId())).isFalse();
        }
        // et les ticks suivants passent aussi : chaque poll ne fait que soumettre un contrôle court
        for (Run r : runs) {
            assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.RUNNING);
        }
    }

    @Test
    void fichierQuiApparaitPuisDevientStable() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("a.csv"), "stableSeconds", 60), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.getOutputRef()).isNull();

        ecrire(localReel("a.csv"), "debut");
        horloge.avancer(30);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        AttenteFichier.Etat etat = AttenteFichier.lire(r.getOutputRef());
        assertThat(etat.signature()).isNotBlank();
        assertThat(etat.depuisMs()).isEqualTo(horloge.instant().toEpochMilli());
        assertThat(r.getDetails()).contains("stabilité");

        horloge.avancer(59);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.RUNNING); // 59 s seulement
        horloge.avancer(1);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("a.csv").contains("stable");
    }

    @Test
    void tailleQuiChangeRepartDeZero() throws Exception {
        ecrire(localReel("a.csv"), "1");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("a.csv"), "stableSeconds", 60), 3600));
        long debut = AttenteFichier.lire(r.getOutputRef()).depuisMs();

        ecrire(localReel("a.csv"), "12345"); // le fichier grossit
        horloge.avancer(50);
        r = tick(exec, r);
        assertThat(AttenteFichier.lire(r.getOutputRef()).depuisMs()).isGreaterThan(debut);

        horloge.avancer(50);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.RUNNING); // 50 s depuis le dernier changement
        horloge.avancer(10);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void motifGlobSurUnRepertoire() throws Exception {
        ecrire(localReel("in/a.txt"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("in"), "pattern", "*.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING); // seul un .txt

        ecrire(localReel("in/b.csv"), "x");
        horloge.avancer(30);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("b.csv").doesNotContain("a.txt");
    }

    @Test
    void repertoireDuMotifAbsentResteEnAttente() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("pas-encore"), "pattern", "*.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.getDetails()).contains("En attente");
    }

    @Test
    void lienSymboliqueNeCorrespondJamaisAuMotif() throws Exception {
        ecrire(localReel("in/reel.dat"), "x");
        Files.createSymbolicLink(localReel("in/lien.csv"), localReel("in/reel.dat"));
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("in"), "pattern", "*.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
    }

    // ---- surveillance locale : disparition ----

    @Test
    void disparitionConcluQuandLeFichierEstParti() throws Exception {
        ecrire(localReel("verrou.lock"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("DISAPPEARS", local("verrou.lock")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.getDetails()).contains("disparition");

        Files.delete(localReel("verrou.lock"));
        horloge.avancer(30);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("disparu");
    }

    // ---- délai, relance, redémarrage ----

    @Test
    void delaiDepasseEchoueAvecLeCode124() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = run(job(payload("APPEARS", local("jamais.csv")), 3600, 0), RunStatus.RUNNING, debut(), null);
        horloge.avancer(3599);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.RUNNING);
        horloge.avancer(1);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getExitCode()).isEqualTo(124);
        assertThat(r.getDetails()).contains("non apparu avant le délai (3600 s)").contains("jamais.csv");
    }

    @Test
    void delaiDepasseEnModeDisparition() throws Exception {
        ecrire(localReel("reste.lock"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = run(job(payload("DISAPPEARS", local("reste.lock")), 600, 0), RunStatus.RUNNING, debut(), null);
        horloge.avancer(600);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("toujours présent après le délai (600 s)");
    }

    @Test
    void relanceApresDelaiRepartAZeroSansEtatPerime() throws Exception {
        ecrire(localReel("a.csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Job job = job(payload("APPEARS", local("a.csv"), "stableSeconds", 60), 3600, 1);
        // état de la tentative précédente : fichier déjà vu « stable depuis une heure »
        String perime = AttenteFichier.ecrire(new AttenteFichier.Etat(
                AttenteFichier.Observation.de(Map.of("a.csv", 1L)).signature(),
                horloge.instant().minusSeconds(3600).toEpochMilli()));
        Run r = run(job, RunStatus.RUNNING, horloge.instant().minusSeconds(3600), perime);
        horloge.avancer(10);
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.PENDING); // délai dépassé, une relance restante

        r = lancer(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING); // l'ancien état ne vaut plus : stabilité à reprendre
        assertThat(AttenteFichier.lire(r.getOutputRef()).depuisMs()).isEqualTo(horloge.instant().toEpochMilli());
    }

    @Test
    void redemarrageDeLOrdonnanceurReprendLAttenteSansPerdreLEtat() throws Exception {
        ecrire(localReel("a.csv"), "x");
        FileWatchExecutor avant = executeur(props());
        Run r = lancer(avant, pending(payload("APPEARS", local("a.csv"), "stableSeconds", 60), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);

        // « redémarrage » : une nouvelle instance, sans aucune mémoire de l'ancienne ; tout vient de la base
        FileWatchExecutor apres = executeur(props());
        horloge.avancer(30);
        assertThat(tick(apres, r).getStatus()).isEqualTo(RunStatus.RUNNING);
        horloge.avancer(31);
        r = tick(apres, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void redemarrageApresLeDelaiEchoueAuPremierPoll() throws Exception {
        FileWatchExecutor apres = executeur(props());
        Run r = run(job(payload("APPEARS", local("jamais.csv")), 60, 0), RunStatus.RUNNING,
                horloge.instant().minusSeconds(7200), null);
        r = tick(apres, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void unPollNeRelanceJamaisUnControleDejaEnCours() throws Exception {
        serveur.bloquerSftp();
        FileWatchExecutor exec = executeur(props());
        Run r = pending(distantPayload("APPEARS", "/x"), 3600);
        exec.dispatch(r);
        attendreQue(() -> serveur.sessionsActives() == 1);
        exec.poll(relire(r));
        exec.poll(relire(r));
        Thread.sleep(300);
        assertThat(serveur.sessionsActives()).isEqualTo(1); // un seul contrôle à la fois
        assertThat(exec.abort(relire(r))).isTrue();
        attendreFin(exec, r);
        attendreQue(() -> serveur.sessionsActives() == 0);
    }

    // ---- sécurité des chemins locaux ----

    @Test
    void cheminAvecPointPointRefuseImmediatement() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("../../etc/passwd")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("..");
    }

    @Test
    void cheminAbsoluHorsRacineRefuse() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", "/etc/passwd"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("hors de la racine");
    }

    @Test
    void lienSymboliqueSortantRefuse() throws Exception {
        Path secret = temp.resolve("secret.txt");
        Files.writeString(secret, "interdit");
        Files.createSymbolicLink(localReel("lien.txt"), secret);
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("lien.txt")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("lien symbolique");
    }

    @Test
    void racinesVidesRefusentLaSurveillanceLocale() throws Exception {
        FileWatchExecutor exec = executeur(new SchedulerProperties());
        Run r = lancer(exec, pending(payload("APPEARS", "a.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("local-root");
    }

    @Test
    void racinePropreAFileWatchPrioritaireSurCelleDeSftp() throws Exception {
        Path autreRacine = Files.createDirectories(temp.resolve("autre-racine"));
        ecrire(autreRacine.resolve("b.csv"), "x");
        SchedulerProperties p = props(); // racine SFTP : sans b.csv
        p.getFilewatch().setLocalRoot(autreRacine.toString());
        FileWatchExecutor exec = executeur(p);
        Run r = lancer(exec, pending(payload("APPEARS", "b.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void surveillanceLocaleSansRacineSftpMaisAvecRacineFileWatch() throws Exception {
        Path racine = Files.createDirectories(temp.resolve("racine-fw"));
        ecrire(racine.resolve("c.csv"), "x");
        SchedulerProperties p = new SchedulerProperties();
        p.getFilewatch().setLocalRoot(racine.toString());
        Run r = lancer(executeur(p), pending(payload("APPEARS", "c.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    // ---- payload et variables ----

    @Test
    void payloadInvalideEchoueProprement() throws Exception {
        FileWatchExecutor exec = executeur(props());
        for (String mauvais : new String[]{"pas du json", "[]", "{}", "{\"path\":\"  \"}",
                "{\"path\":\"a\",\"mode\":\"NIMPORTE\"}",
                "{\"path\":\"a\",\"stableSeconds\":-1}",
                "{\"path\":\"a\",\"stableSeconds\":\"dix\"}",
                "{\"path\":\"a\",\"stableSeconds\":3600}", // jamais atteignable avant le délai du job (3600 s)
                "{\"path\":\"a\",\"patern\":\"*.csv\"}",
                "{\"path\":\"a\",\"pattern\":\"x/y\"}",
                "{\"path\":\"a\",\"pattern\":\"\"}",
                "{\"path\":\"a\\nb\"}",
                "{\"path\":\"a\",\"connexion\":3}"}) {
            Run r = lancer(exec, pending(mauvais));
            assertThat(r.getStatus()).as(mauvais).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).as(mauvais).contains("Payload FILE_WATCH invalide");
        }
    }

    @Test
    void variablesRenduesDansLeChemin() throws Exception {
        ecrire(localReel("2026-11-09.csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("{{DATE_PRODUCTION}}.csv")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void variableInconnueEchoueImmediatement() throws Exception {
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", local("{{INCONNUE}}.csv")), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Variable inconnue : INCONNUE");
    }

    @Test
    void variableContenantPointPointRefuseeApresLeRendu() throws Exception {
        variable("CHEMIN", "../dehors");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(payload("APPEARS", "{{CHEMIN}}/x"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("..");
    }

    // ---- surveillance distante ----

    @Test
    void fichierDistantDejaPresent() throws Exception {
        ecrire(distant.resolve("in/a.csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/in/a.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("a.csv");
        assertThat(serveur.sessionsActives()).isZero(); // session de contrôle refermée
    }

    @Test
    void fichierDistantQuiApparaitPlusTardEtSurveillanceSansRacineLocale() throws Exception {
        FileWatchExecutor exec = executeur(new SchedulerProperties()); // aucune racine locale : le distant reste possible
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/in/a.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        ecrire(distant.resolve("in/a.csv"), "x");
        horloge.avancer(30);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void fichierDistantAvecMotifEtStabilite() throws Exception {
        ecrire(distant.resolve("in/a.csv"), "1");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/in", "pattern", "*.csv", "stableSeconds", 60), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        horloge.avancer(60);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void disparitionDUnFichierDistant() throws Exception {
        ecrire(distant.resolve("verrou.lock"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(distantPayload("DISAPPEARS", "/verrou.lock"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        Files.delete(distant.resolve("verrou.lock"));
        horloge.avancer(30);
        assertThat(tick(exec, r).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void nomDeFichierDistantEgalAuSecretMasque() throws Exception {
        ecrire(distant.resolve(MDP + ".csv"), "x");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/", "pattern", "*.csv"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("***.csv").doesNotContain(MDP);
    }

    @Test
    void empreinteInattendueEchoueImmediatement() throws Exception {
        connexion("srv-faux", "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "ssh-mdp", serveur.port());
        Map<String, Object> p = distantPayload("APPEARS", "/x");
        p.put("connexion", "srv-faux");
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(p, 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Empreinte de clé d'hôte inattendue");
    }

    @Test
    void authentificationRefuseeEchoueImmediatementSansLeSecret() throws Exception {
        serveur.authentification((u, m) -> false);
        FileWatchExecutor exec = executeur(props());
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/x"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Authentification refusée").doesNotContain(MDP);
    }

    @Test
    void secretHorsDeLApplicationOuIntrouvableEchoueImmediatement() throws Exception {
        Connexion pirate = connexion("srv-pirate", serveur.empreinte(), "ssh-mdp", serveur.port());
        pirate.setSecretRef("DB_PASSWORD");
        connexionRepository.save(pirate);
        connexion("srv-sans", serveur.empreinte(), "absente", serveur.port());
        FileWatchExecutor exec = executeur(props());
        for (String[] cas : new String[][]{{"srv-pirate", "Référence de secret"},
                {"srv-sans", "Secret introuvable : " + app.getCode() + "_absente"},
                {"inconnue", "Connexion introuvable"}}) {
            Map<String, Object> p = distantPayload("APPEARS", "/x");
            p.put("connexion", cas[0]);
            Run r = lancer(exec, pending(p, 3600));
            assertThat(r.getStatus()).as(cas[0]).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).as(cas[0]).contains(cas[1]);
        }
    }

    @Test
    void serveurInjoignableEstTransitoireJusquAuDelai() throws Exception {
        int portFerme;
        try (ServerSocket s = new ServerSocket(0)) {
            portFerme = s.getLocalPort();
        }
        connexion("srv-ferme", serveur.empreinte(), "ssh-mdp", portFerme);
        Map<String, Object> p = distantPayload("APPEARS", "/x");
        p.put("connexion", "srv-ferme");
        FileWatchExecutor exec = executeur(props());
        Run r = run(job(p, 3600, 0), RunStatus.PENDING, null, null);
        r = lancer(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING); // pas d'échec : le serveur reviendra peut-être
        assertThat(r.getDetails()).contains("dernier contrôle en erreur");

        horloge.avancer(3601); // started_at vient de l'horloge réelle, un peu après le début de l'horloge de test
        r = tick(exec, r);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("non apparu avant le délai").contains("dernière erreur de contrôle");
    }

    @Test
    void controleDistantBorneParLeDelaiDeControle() throws Exception {
        serveur.bloquerSftp();
        SchedulerProperties p = props();
        p.getFilewatch().setCheckTimeoutSeconds(1);
        FileWatchExecutor exec = executeur(p);
        Run r = lancer(exec, pending(distantPayload("APPEARS", "/x"), 3600));
        assertThat(r.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.getDetails()).contains("dernier contrôle en erreur");
        attendreQue(() -> serveur.sessionsActives() == 0);
    }

    @Test
    void abortFermeLaSessionDuControleEnCours() throws Exception {
        serveur.bloquerSftp();
        FileWatchExecutor exec = executeur(props());
        Run r = pending(distantPayload("APPEARS", "/x"), 3600);
        exec.dispatch(r);
        attendreQue(() -> serveur.sessionsActives() == 1);
        assertThat(exec.abort(relire(r))).isTrue();
        attendreFin(exec, r);
        attendreQue(() -> serveur.sessionsActives() == 0);
        assertThat(exec.abort(relire(r))).isFalse(); // rien à interrompre entre deux contrôles
        assertThat(relire(r).getStatus()).isEqualTo(RunStatus.RUNNING); // l'état est l'affaire de l'opérateur
    }

    // ---- intégration au moteur ----

    @Test
    void leTickAvanceUneAttenteViaLePoll() throws Exception {
        Run r = run(job(payload("APPEARS", local("tick.csv")), 3600, 0), RunStatus.WAITING, null, null);
        runScheduler.advance(); // WAITING -> PENDING
        runScheduler.advance(); // PENDING -> dispatch (premier contrôle : absent)
        attendreQue(() -> !executeurDuContexte.estEnCours(r.getId()) && relire(r).getStatus() == RunStatus.RUNNING);
        assertThat(relire(r).getDetails()).contains("En attente");

        ecrire(localReel("tick.csv"), "x");
        runScheduler.advance(); // le poll soumet un contrôle qui conclut
        attendreQue(() -> relire(r).getStatus() == RunStatus.DONE_OK);
    }

    @Test
    void reconciliationNeTuePasUneAttenteVivanteMaisFiltreDeSecuriteApresLeDelai() throws Exception {
        Run vivante = run(job(payload("APPEARS", local("v.csv")), 4 * 3600, 0), RunStatus.RUNNING,
                Instant.now().minus(Duration.ofHours(2)), null);
        Run perdue = run(job(payload("APPEARS", local("p.csv")), 4 * 3600, 0), RunStatus.RUNNING,
                Instant.now().minus(Duration.ofHours(5)), null);
        runScheduler.reconcileOrphans();
        assertThat(relire(vivante).getStatus()).isEqualTo(RunStatus.RUNNING); // sous son délai : le poll la reprend
        assertThat(relire(perdue).getStatus()).isEqualTo(RunStatus.DONE_KO); // filet : le poll aurait dû conclure
        assertThat(relire(perdue).getDetails()).contains("poll").doesNotContain("exécution locale");
    }

    @Test
    void progressionNEcraseJamaisUnRunTermine() throws Exception {
        Run fini = run(job(payload("APPEARS", local("x.csv")), 3600, 0), RunStatus.DONE_OK, Instant.now(), "file-watch");
        assertThat(runRepository.updateProgression(fini.getId(), "file-watch:{}", "écrasé")).isZero();
        assertThat(relire(fini).getOutputRef()).isEqualTo("file-watch");
        Run actif = run(job(payload("APPEARS", local("x.csv")), 3600, 0), RunStatus.RUNNING, Instant.now(), null);
        assertThat(runRepository.updateProgression(actif.getId(), "file-watch:{}", "ok")).isEqualTo(1);
        assertThat(relire(actif).getDetails()).isEqualTo("ok");
        assertThat(relire(actif).getStatus()).isEqualTo(RunStatus.RUNNING);
    }
}
