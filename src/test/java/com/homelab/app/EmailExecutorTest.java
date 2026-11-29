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
import com.homelab.app.scheduler.run.executors.EmailExecutor;
import com.homelab.app.scheduler.secrets.EnvSecretProvider;
import com.homelab.app.scheduler.secrets.SecretProvider;
import com.icegreen.greenmail.configuration.GreenMailConfiguration;
import com.icegreen.greenmail.user.GreenMailUser;
import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Jobs EMAIL : envoi réel vers un serveur SMTP embarqué (GreenMail, ou {@link MiniSmtp} pour les cas limites),
 * variables, anti-injection d'en-têtes, secrets, TLS validé (certificat de test accepté par
 * {@code scheduler.email.ca-file}), délais, abort et sémantique « au moins une fois ».
 */
@SpringBootTest
@AutoConfigureMockMvc
class EmailExecutorTest {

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
    private static final String DE = "ordonnanceur@homelab.local";

    /** Fournisseur de secrets de test : seules les références finissant par {@code _smtppwd} existent. */
    @TestConfiguration
    static class Secrets {
        @Bean
        @Primary
        SecretProvider secretsDeTest() {
            return new EnvSecretProvider(nom -> nom != null && nom.endsWith("_smtppwd") ? SECRET : null);
        }
    }

    @DynamicPropertySource
    static void autoriteDeTest(DynamicPropertyRegistry registry) {
        registry.add("scheduler.email.ca-file", () -> TlsDeTest.caPem().toString());
    }

    @Autowired EmailExecutor executor;
    @Autowired MockMvc mockMvc;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;

    private Environment app;
    private Production production;
    private final List<GreenMail> serveurs = new ArrayList<>();
    private final List<MiniSmtp> minis = new ArrayList<>();

    @BeforeEach
    void preparer() {
        int n = SEQ.incrementAndGet();
        Environment a = new Environment();
        a.setCode("MAIL" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-mail-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
    }

    @AfterEach
    void arreter() {
        serveurs.forEach(GreenMail::stop);
        minis.forEach(MiniSmtp::close);
    }

    // ---------- serveurs de test ----------

    /** SMTP en clair, sans authentification exigée. */
    private GreenMail serveurClair() {
        GreenMail g = new GreenMail(new ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP))
                .withConfiguration(GreenMailConfiguration.aConfig().withDisabledAuthentication());
        g.start();
        serveurs.add(g);
        return g;
    }

    /** SMTPS (TLS implicite, certificat de {@link TlsDeTest}) avec un compte {@code scheduler}. */
    private GreenMail serveurTls(String motDePasse) {
        return serveurTls(motDePasse, "127.0.0.1");
    }

    private GreenMail serveurTls(String motDePasse, String adresseDEcoute) {
        GreenMail g = new GreenMail(new ServerSetup(0, adresseDEcoute, ServerSetup.PROTOCOL_SMTPS))
                .withConfiguration(GreenMailConfiguration.aConfig().withUser("scheduler@homelab.local", "scheduler", motDePasse));
        g.start();
        serveurs.add(g);
        return g;
    }

    private MiniSmtp mini() throws Exception {
        MiniSmtp m = new MiniSmtp();
        minis.add(m);
        return m;
    }

    private static int port(GreenMail g) {
        return g.getSmtp() != null ? g.getSmtp().getPort() : g.getSmtps().getPort();
    }

    // ---------- données ----------

    private Connexion connexion(String nom, String host, int port, String options, boolean compte) {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.SMTP);
        c.setHost(host);
        c.setPort(port);
        if (compte) {
            c.setUsername("scheduler");
            c.setSecretRef(app.getCode() + "_smtppwd");
        }
        c.setOptions(options);
        return connexionRepository.save(c);
    }

    /** Connexion en clair sans compte vers ce port, nommée {@code relais}. */
    private void relais(int port) {
        connexion("relais", "127.0.0.1", port, "{\"from\":\"" + DE + "\"}", false);
    }

    /** Connexion TLS implicite avec compte vers ce port, nommée {@code relais}. */
    private void relaisTls(int port) {
        connexion("relais", "localhost", port, "{\"ssl\":true,\"from\":\"" + DE + "\"}", true);
    }

    private void variable(String nom, String valeur, boolean secrete) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(production.getChain().getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secrete);
        variableRepository.save(v);
    }

    private static Map<String, Object> courrier(Object to, String sujet, String corps) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connexion", "relais");
        m.put("to", to);
        m.put("subject", sujet);
        m.put("body", corps);
        return m;
    }

    private static String json(Map<String, Object> payload) throws Exception {
        return MAPPER.writeValueAsString(payload);
    }

    private Run demarrer(String payload, int timeoutSeconds, int retries) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("mail-" + SEQ.incrementAndGet());
        job.setType(JobType.EMAIL);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(timeoutSeconds);
        job.setRetryCount(retries);
        job.setRetryDelaySeconds(0);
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

    private Run lancer(Map<String, Object> payload) throws Exception {
        return attendreFin(demarrer(json(payload), 30, 0), 10_000);
    }

    private Run attendreFin(Run r, long maxMs) throws Exception {
        return attendre(r, maxMs, RunStatus.DONE_OK, RunStatus.DONE_KO);
    }

    private Run attendre(Run r, long maxMs, RunStatus... etats) throws Exception {
        long limite = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < limite) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            if (List.of(etats).contains(relu.getStatus())) {
                return relu;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Le run n'a pas atteint " + List.of(etats) + " : "
                + runRepository.findById(r.getId()).orElseThrow().getStatus());
    }

    private static Set<String> boites(GreenMail g) throws Exception {
        Set<String> avecCourrier = new TreeSet<>();
        for (GreenMailUser u : g.getUserManager().listUser()) {
            if (g.getManagers().getImapHostManager().getInbox(u).getMessageCount() > 0) {
                avecCourrier.add(u.getEmail());
            }
        }
        return avecCourrier;
    }

    private static void aucunCourrier(GreenMail g) {
        assertThat(g.getReceivedMessages()).isEmpty();
    }

    // ---------- succès ----------

    @Test
    void envoieUnCourrierTexteAuxTroisTypesDeDestinataires() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        Map<String, Object> payload = courrier(List.of("a@x.fr"), "Rapport é", "Bonjour\nLigne 2 — é");
        payload.put("cc", List.of("c@x.fr"));
        payload.put("bcc", List.of("b@x.fr"));
        Run r = lancer(payload);

        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getExitCode()).isZero();
        assertThat(r.getDetails()).contains("Courrier accepté").contains("127.0.0.1:" + port(g))
                .contains("à : 1, cc : 1, cci : 1").contains("Rapport é").contains("réponse : 250")
                .doesNotContain("Bonjour").doesNotContain("a@x.fr").doesNotContain("b@x.fr");
        assertThat(boites(g)).containsExactly("a@x.fr", "b@x.fr", "c@x.fr");
        MimeMessage m = g.getReceivedMessages()[0];
        assertThat(m.getSubject()).isEqualTo("Rapport é");
        assertThat(m.getContentType()).startsWith("text/plain");
        assertThat(m.getContent().toString().replace("\r\n", "\n").strip()).isEqualTo("Bonjour\nLigne 2 — é");
        assertThat(m.getFrom()[0].toString()).isEqualTo(DE);
        assertThat(m.getHeader("To", ",")).isEqualTo("a@x.fr");
        assertThat(m.getHeader("Cc", ",")).isEqualTo("c@x.fr");
        assertThat(m.getHeader("Bcc")).as("le cci n'apparaît jamais dans les en-têtes").isNull();
    }

    @Test
    void variablesRenduesDansSujetCorpsEtAdresse() throws Exception {
        variable("DEST", "dest@x.fr", false);
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("{{DEST}}"), "Rapport du {{DATE_PRODUCTION}}", "Chaîne {{CHAINE}} \"citée\" [ok]"));

        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(boites(g)).containsExactly("dest@x.fr");
        MimeMessage m = g.getReceivedMessages()[0];
        assertThat(m.getSubject()).isEqualTo("Rapport du 2026-11-09");
        assertThat(m.getContent().toString()).contains("Chaîne chaine-mail-").contains("\"citée\" [ok]");
    }

    @Test
    void htmlEchappeLesValeursSubstituees() throws Exception {
        variable("X", "<script>alert(1)</script> & co", false);
        GreenMail g = serveurClair();
        relais(port(g));
        Map<String, Object> payload = courrier(List.of("a@x.fr"), "Sujet <{{X}}>", "<p>{{X}}</p>");
        payload.put("html", true);
        Run r = lancer(payload);

        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        MimeMessage m = g.getReceivedMessages()[0];
        assertThat(m.getContentType()).startsWith("text/html");
        assertThat(m.getContent().toString().strip()).isEqualTo("<p>&lt;script&gt;alert(1)&lt;/script&gt; &amp; co</p>");
        // le sujet est un texte brut : jamais d'échappement HTML
        assertThat(m.getSubject()).isEqualTo("Sujet <<script>alert(1)</script> & co>");
    }

    // ---------- payload et variables ----------

    @Test
    void variableInconnueEchoueSansRienEnvoyer() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "Bonjour {{INCONNUE}}", "x"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Variable inconnue : INCONNUE");
        aucunCourrier(g);
    }

    @Test
    void payloadInvalides() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        assertThat(attendreFin(demarrer("pas du json", 30, 0), 10_000).getDetails()).contains("Payload EMAIL invalide");
        assertThat(attendreFin(demarrer("[1,2]", 30, 0), 10_000).getDetails()).contains("Payload EMAIL invalide");
        assertThat(lancer(Map.of("to", List.of("a@x.fr"), "subject", "s")).getDetails())
                .contains("« connexion » obligatoire");
        assertThat(lancer(Map.of("connexion", "relais", "subject", "s")).getDetails())
                .contains("au moins un destinataire");
        assertThat(lancer(Map.of("connexion", "relais", "to", List.of(), "subject", "s")).getDetails())
                .contains("au moins un destinataire");
        assertThat(lancer(Map.of("connexion", "relais", "to", List.of("a@x.fr"))).getDetails())
                .contains("« subject » obligatoire");
        assertThat(lancer(Map.of("connexion", "relais", "to", "a@x.fr", "subject", "s")).getDetails())
                .contains("« to » doit être une liste");
        assertThat(lancer(Map.of("connexion", "relais", "to", List.of(5), "subject", "s")).getDetails())
                .contains("« to » doit être une liste de chaînes");
        Map<String, Object> html = courrier(List.of("a@x.fr"), "s", "b");
        html.put("html", "oui");
        assertThat(lancer(html).getDetails()).contains("« html » doit être un booléen");
        aucunCourrier(g);
    }

    @Test
    void champInconnuRefuse_enParticulierLExpediteur() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        Map<String, Object> payload = courrier(List.of("a@x.fr"), "s", "b");
        payload.put("from", "usurpe@banque.fr");
        Run r = lancer(payload);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("champ inconnu « from »");
        aucunCourrier(g);
    }

    @Test
    void adresseInvalideRefusee() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("a@x.fr", "pas-une-adresse"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Adresse invalide").contains("to[1]");
        Run listeDansUneChaine = lancer(courrier(List.of("a@x.fr,b@x.fr"), "s", "b"));
        assertThat(listeDansUneChaine.getStatus()).isEqualTo(RunStatus.DONE_KO);
        aucunCourrier(g);
    }

    @Test
    void sautDeLigneDansLeSujetRefuse() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "Bonjour\r\nBcc: victime@y.fr", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("caractère de contrôle");
        aucunCourrier(g);
    }

    @Test
    void sautDeLigneVenantDUneVariableRefuseDansLeSujetEtLesAdresses() throws Exception {
        variable("SUJET", "Rapport\nBcc: victime@y.fr", false);
        variable("DEST", "a@x.fr\r\nBcc: victime@y.fr", false);
        GreenMail g = serveurClair();
        relais(port(g));
        Run sujet = lancer(courrier(List.of("a@x.fr"), "{{SUJET}}", "b"));
        assertThat(sujet.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(sujet.getDetails()).contains("caractère de contrôle");
        Run adresse = lancer(courrier(List.of("{{DEST}}"), "s", "b"));
        assertThat(adresse.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(adresse.getDetails()).contains("caractère de contrôle").doesNotContain("victime@y.fr");
        Map<String, Object> cc = courrier(List.of("a@x.fr"), "s", "b");
        cc.put("cc", List.of("{{DEST}}"));
        assertThat(lancer(cc).getStatus()).isEqualTo(RunStatus.DONE_KO);
        aucunCourrier(g);
    }

    @Test
    void plafonds() throws Exception {
        GreenMail g = serveurClair();
        relais(port(g));
        List<String> trop = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            trop.add("u" + i + "@x.fr");
        }
        Run destinataires = lancer(courrier(trop, "s", "b"));
        assertThat(destinataires.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(destinataires.getDetails()).contains("plus de 50 destinataires");
        // le plafond compte to + cc + bcc
        Map<String, Object> repartis = courrier(trop.subList(0, 20), "s", "b");
        repartis.put("cc", trop.subList(20, 40));
        repartis.put("bcc", trop.subList(40, 51));
        assertThat(lancer(repartis).getDetails()).contains("plus de 50 destinataires");

        Run corps = lancer(courrier(List.of("a@x.fr"), "s", "x".repeat(100_001)));
        assertThat(corps.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(corps.getDetails()).contains("Corps trop long").contains("100000");
        Run sujet = lancer(courrier(List.of("a@x.fr"), "s".repeat(256), "b"));
        assertThat(sujet.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(sujet.getDetails()).contains("Sujet trop long");
        aucunCourrier(g);

        Run limite = lancer(courrier(List.of("a@x.fr"), "s".repeat(255), "x".repeat(100_000)));
        assertThat(limite.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    // ---------- connexion et secrets ----------

    @Test
    void connexionInconnueOuDeMauvaisType() throws Exception {
        Connexion jdbc = new Connexion();
        jdbc.setEnvironment(environnementD());
        jdbc.setName("base");
        jdbc.setType(ConnexionType.JDBC);
        jdbc.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        connexionRepository.save(jdbc);
        Map<String, Object> inconnue = courrier(List.of("a@x.fr"), "s", "b");
        inconnue.put("connexion", "absente");
        assertThat(lancer(inconnue).getDetails()).contains("Connexion introuvable : absente");
        Map<String, Object> mauvaisType = courrier(List.of("a@x.fr"), "s", "b");
        mauvaisType.put("connexion", "base");
        assertThat(lancer(mauvaisType).getDetails()).contains("n'est pas de type SMTP");
    }

    @Test
    void connexionDUnAutreEnvironnementRefusee() throws Exception {
        Environment autre = new Environment();
        autre.setCode("AUTRE" + System.nanoTime());
        autre = environmentRepository.save(autre);
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(autre));
        c.setName("etrangere");
        c.setType(ConnexionType.SMTP);
        c.setHost("127.0.0.1");
        c.setOptions("{\"from\":\"" + DE + "\"}");
        connexionRepository.save(c);
        Map<String, Object> payload = courrier(List.of("a@x.fr"), "s", "b");
        payload.put("connexion", "etrangere");
        Run r = lancer(payload);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Connexion introuvable : etrangere");
    }

    @Test
    void secretDUneAutreApplicationRefuseSansLeLire() throws Exception {
        // connexion créée hors API : le run refuse aussi la référence, sans jamais lire le secret
        Connexion c = connexion("relais", "127.0.0.1", 25, "{\"starttls\":true,\"from\":\"" + DE + "\"}", true);
        c.setSecretRef("DB_PASSWORD");
        connexionRepository.save(c);
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Référence de secret");
    }

    @Test
    void secretIntrouvable() throws Exception {
        Connexion c = connexion("relais", "127.0.0.1", 25, "{\"starttls\":true,\"from\":\"" + DE + "\"}", true);
        c.setSecretRef(app.getCode() + "_absente");
        connexionRepository.save(c);
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Secret introuvable : " + app.getCode() + "_absente");
    }

    @Test
    void optionsOuCompteNonSurRefusesAuRun() throws Exception {
        connexion("injection", "127.0.0.1", 25, "{\"from\":\"" + DE + "\",\"mail.smtp.ssl.trust\":\"*\"}", false);
        Map<String, Object> a = courrier(List.of("a@x.fr"), "s", "b");
        a.put("connexion", "injection");
        assertThat(lancer(a).getDetails()).contains("Option SMTP inconnue");

        connexion("clair", "127.0.0.1", 25, "{\"from\":\"" + DE + "\"}", true); // compte sans TLS
        Map<String, Object> b = courrier(List.of("a@x.fr"), "s", "b");
        b.put("connexion", "clair");
        assertThat(lancer(b).getDetails()).contains("exige TLS");
    }

    @Test
    void authentificationTlsReussieSansFuiteDuMotDePasse() throws Exception {
        GreenMail g = serveurTls(SECRET);
        relaisTls(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "Sujet", "Corps"));
        assertThat(r.getStatus()).as(r.getDetails()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).doesNotContain(SECRET);
        assertThat(g.getReceivedMessages()).hasSize(1);
        assertThat(g.getReceivedMessages()[0].getSubject()).isEqualTo("Sujet");
    }

    @Test
    void mauvaisMotDePasseEchoueSansFuite() throws Exception {
        GreenMail g = serveurTls("un-autre-mot-de-passe");
        relaisTls(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "Sujet", "Corps"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("535").doesNotContain(SECRET).doesNotContain("un-autre-mot-de-passe");
        aucunCourrier(g);
    }

    @Test
    void starttlsExigeMaisNonProposeJamaisDeRepliEnClair() throws Exception {
        GreenMail g = serveurClair(); // ne propose pas STARTTLS
        connexion("relais", "127.0.0.1", port(g), "{\"starttls\":true,\"from\":\"" + DE + "\"}", false);
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).containsIgnoringCase("STARTTLS");
        aucunCourrier(g);
    }

    @Test
    void certificatQuiNeCouvrePasLeNomDHoteRefuse() throws Exception {
        // le certificat de test couvre localhost et 127.0.0.1 ; 127.0.0.2 (même boucle locale) n'est pas dans ses SAN
        GreenMail g = serveurTls(SECRET, "0.0.0.0");
        connexion("relais", "127.0.0.2", port(g), "{\"ssl\":true,\"from\":\"" + DE + "\"}", true);
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).containsIgnoringCase("subject alternative").doesNotContain(SECRET);
        aucunCourrier(g);
    }

    // ---------- secrets dans le contenu ----------

    @Test
    void variableSecreteRefuseeDansLeCourrier() throws Exception {
        variable("API_TOKEN", "jeton-tres-secret", true);
        GreenMail g = serveurClair();
        relais(port(g));
        for (Map<String, Object> payload : List.of(
                courrier(List.of("a@x.fr"), "s", "Le jeton est {{API_TOKEN}}"),
                courrier(List.of("a@x.fr"), "Jeton {{API_TOKEN}}", "b"))) {
            Run r = lancer(payload);
            assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).contains("variable secrète").doesNotContain("jeton-tres-secret");
        }
        aucunCourrier(g);
    }

    @Test
    void variableSecreteCourteAussiRefuseeParEgalite() throws Exception {
        variable("PIN", "ab", true);
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "code {{PIN}}"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        // (le secret « ab » est lui-même masqué dans le message : on cherche un passage qui ne le contient pas)
        assertThat(r.getDetails()).contains("secrète ne peut pas figurer");
        // un texte qui contient seulement « ab » (secret trop court pour la recherche par valeur) reste permis
        assertThat(lancer(courrier(List.of("a@x.fr"), "s", "un cabinet")).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void valeurDeSecretEcriteEnClairDansLeCorpsRefusee() throws Exception {
        variable("API_TOKEN", "jeton-litteral-123", true);
        GreenMail g = serveurClair();
        relais(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "voici jeton-litteral-123 en clair"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("valeur d'un secret").doesNotContain("jeton-litteral-123");
        aucunCourrier(g);
    }

    @Test
    void motDePasseDeLaConnexionRefuseDansLeCourrier() throws Exception {
        GreenMail g = serveurTls(SECRET);
        relaisTls(port(g));
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "mon mot de passe est " + SECRET));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("valeur d'un secret").doesNotContain(SECRET);
        aucunCourrier(g);
        // même par une variable ordinaire qui contiendrait la même valeur
        variable("COPIE", SECRET, false);
        Run copie = lancer(courrier(List.of("a@x.fr"), "s", "{{COPIE}}"));
        assertThat(copie.getStatus()).isEqualTo(RunStatus.DONE_KO);
        aucunCourrier(g);
    }

    // ---------- cas limites du protocole ----------

    @Test
    void destinataireRefuseAuRcptNeLivreRienANiPersonne() throws Exception {
        MiniSmtp m = mini();
        m.refuseDestinataire = adresse -> adresse.startsWith("refuse");
        relais(m.port());
        Run r = lancer(courrier(List.of("ok@x.fr", "refuse@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("550");
        assertThat(m.commandesData.get()).as("aucun corps envoyé : pas de livraison partielle").isZero();
    }

    @Test
    void fermetureSansQuitApresAcceptationResteUnSucces() throws Exception {
        MiniSmtp m = mini();
        m.coupeAuQuit = true;
        relais(m.port());
        Run r = lancer(courrier(List.of("a@x.fr"), "s", "b"));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(m.messages).hasSize(1);
    }

    @Test
    void envoiIncertainEstRejoueDoncLeDestinatairePeutRecevoirDeuxFois() throws Exception {
        MiniSmtp m = mini();
        m.repondreApresData = false; // le corps est reçu, la réponse n'arrive jamais : issue incertaine
        relais(m.port());
        Run r = demarrer(json(courrier(List.of("a@x.fr"), "s", "b")), 1, 1);
        Run enRetry = attendre(r, 10_000, RunStatus.PENDING);
        assertThat(enRetry.getDetails()).contains("Délai dépassé");
        assertThat(m.messages).hasSize(1);

        m.repondreApresData = true;
        executor.dispatch(enRetry); // le moteur rejoue le run PENDING
        Run fin = attendreFin(r, 10_000);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(m.messages).as("au moins une fois : le courrier est parti deux fois").hasSize(2);
    }

    // ---------- délais et abort ----------

    @Test
    void delaiDepasseQuandLeServeurNeRepondPas() throws Exception {
        MiniSmtp m = mini();
        m.muet = true;
        relais(m.port());
        long debut = System.nanoTime();
        Run r = attendreFin(demarrer(json(courrier(List.of("a@x.fr"), "s", "b")), 1, 0), 15_000);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé");
        assertThat((System.nanoTime() - debut) / 1_000_000).isLessThan(5_000);
    }

    @Test
    void delaiGlobalMemeQuandLeServeurRepondGoutteAGoutte() throws Exception {
        MiniSmtp m = mini();
        m.banniereLenteMs = 300; // un caractère toutes les 300 ms : le délai de lecture (1 s) ne se déclenche jamais
        relais(m.port());
        long debut = System.nanoTime();
        Run r = attendreFin(demarrer(json(courrier(List.of("a@x.fr"), "s", "b")), 1, 0), 15_000);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé");
        assertThat((System.nanoTime() - debut) / 1_000_000).isLessThan(4_000);
    }

    @Test
    void abortLibereLEnvoiBloque() throws Exception {
        MiniSmtp m = mini();
        m.muet = true;
        relais(m.port());
        long debut = System.nanoTime();
        Run r = demarrer(json(courrier(List.of("a@x.fr"), "s", "b")), 60, 0);
        Thread.sleep(500);
        assertThat(executor.abort(r)).isTrue();
        Run fin = attendreFin(r, 10_000);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.getDetails()).contains("annulé");
        assertThat((System.nanoTime() - debut) / 1_000_000).isLessThan(8_000);
        // L'état annulable est retiré par le thread d'exécution juste APRÈS l'état terminal du run : sur une machine
        // lente le test pouvait réannuler dans cet intervalle. On laisse le thread finir avant de conclure.
        long limite = System.currentTimeMillis() + 5_000;
        while (executor.abort(r) && System.currentTimeMillis() < limite) {
            Thread.sleep(25);
        }
        assertThat(executor.abort(r)).as("plus rien à annuler").isFalse();
    }

    // ---------- test de connexion ----------

    private MvcResult tester(Connexion c) throws Exception {
        return mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk()).andReturn();
    }

    @Test
    void testDeConnexionEnClairSansCompte() throws Exception {
        GreenMail g = serveurClair();
        Connexion c = connexion("relais", "127.0.0.1", port(g), "{\"from\":\"" + DE + "\"}", false);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        aucunCourrier(g); // le test n'envoie jamais de courrier
    }

    @Test
    void testDeConnexionTlsAuthentifie() throws Exception {
        GreenMail g = serveurTls(SECRET);
        Connexion c = connexion("relais", "localhost", port(g), "{\"ssl\":true,\"from\":\"" + DE + "\"}", true);
        MvcResult r = tester(c);
        assertThat(MAPPER.readTree(r.getResponse().getContentAsString()).get("ok").asBoolean())
                .as(r.getResponse().getContentAsString()).isTrue();
        assertThat(r.getResponse().getContentAsString()).doesNotContain(SECRET);
        aucunCourrier(g);
    }

    @Test
    void testDeConnexionMauvaisMotDePasseSansFuite() throws Exception {
        GreenMail g = serveurTls("un-autre-mot-de-passe");
        Connexion c = connexion("relais", "localhost", port(g), "{\"ssl\":true,\"from\":\"" + DE + "\"}", true);
        MvcResult r = tester(c);
        String corps = r.getResponse().getContentAsString();
        assertThat(MAPPER.readTree(corps).get("ok").asBoolean()).isFalse();
        assertThat(corps).contains("535").doesNotContain(SECRET).doesNotContain("un-autre-mot-de-passe");
    }

    @Test
    void testDeConnexionInjoignable() throws Exception {
        Connexion c = connexion("relais", "127.0.0.1", 1, "{\"from\":\"" + DE + "\"}", false);
        mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test")).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false));
    }
}
