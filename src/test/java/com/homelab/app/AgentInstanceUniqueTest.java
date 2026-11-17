package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.ConnexionConcurrente;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.socket.CloseStatus;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Instance unique d'agent : une autre installation (instance différente) face à une session vivante est refusée avec
 * le code 4409, sans toucher à la ligne ; sans instance, la dernière connexion gagne comme avant.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentInstanceUniqueTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String I1 = "3f2b8c1e-0000-4000-8000-000000000001";
    private static final String I2 = "9a7d5e2f-0000-4000-8000-000000000002";

    /** Événements temps réel vus par la réplique (diffusés localement). */
    static final List<EvenementTempsReel> VUS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Capture {
        @Bean
        AbonneEvenements captureInstanceUnique() {
            return VUS::add;
        }
    }

    @LocalServerPort int port;
    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired JdbcTemplate jdbc;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    private record Declare(Long id, String nom, String jeton) {
    }

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
        VUS.clear();
    }

    private Declare declarer() {
        String nom = "uniq-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree c = service.creer(nom, null, null, "test");
        return new Declare(c.agent().getId(), nom, c.jeton());
    }

    private FauxAgent connecter(Declare d) throws Exception {
        FauxAgent a = FauxAgent.connecter(port, d.jeton());
        ouverts.add(a);
        return a;
    }

    /** Connecte un agent et dit BONJOUR avec l'instance donnée ; rend l'agent sans attendre la réponse. */
    private FauxAgent bonjour(Declare d, String hote, String instance) throws Exception {
        FauxAgent a = connecter(d);
        MessageAgent.Bonjour b = FauxAgent.bonjour(d.nom(), "1.0.0", instance);
        a.envoyer(new MessageAgent.Bonjour(b.nom(), b.version(), 1, b.java(), b.os(), hote, Instant.now(),
                List.of(), List.of(), List.of(), instance));
        return a;
    }

    private static boolean accueilli(FauxAgent a) {
        return a.recus().stream().anyMatch(MessageAgent.Bienvenue.class::isInstance);
    }

    private static void attendreAccueil(FauxAgent a) throws Exception {
        a.attendre(MessageAgent.Bienvenue.class, DELAI);
    }

    private void attendreRefus(FauxAgent a) throws Exception {
        assertThat(a.attendreFermeture(DELAI)).as("connexion fermée").isTrue();
        assertThat(a.fermeture().getCode()).isEqualTo(ConnexionConcurrente.CODE);
    }

    private Map<String, Object> ligne(Long id) {
        return jdbc.queryForMap("select * from agent where id = ?", id);
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Condition non atteinte en " + DELAI + " : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private void vieillir(Long id, long secondes) {
        jdbc.update("update agent set dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(secondes)), id);
    }

    @Test
    void memeInstanceLaNouvelleSessionRemplaceLAncienne() throws Exception {
        Declare d = declarer();
        FauxAgent premier = bonjour(d, "h1", I1);
        attendreAccueil(premier);
        FauxAgent second = bonjour(d, "h1", I1);
        attendreAccueil(second);
        assertThat(premier.attendreFermeture(DELAI)).isTrue();
        assertThat(premier.fermeture().getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
        assertThat(premier.fermeture().getReason()).contains("remplacée");
    }

    @Test
    void instanceDifferenteEstRefuseeAvecLeCode4409() throws Exception {
        Declare d = declarer();
        FauxAgent premier = bonjour(d, "hote-premier", I1);
        attendreAccueil(premier);
        Map<String, Object> avant = ligne(d.id());

        FauxAgent second = bonjour(d, "hote-second", I2);
        attendreRefus(second);
        assertThat(second.fermeture().getReason()).startsWith("agent déjà connecté depuis hote-premier");
        assertThat(second.fermeture().getReason()).contains("(instance " + I1.substring(0, 8) + ")");
        assertThat(accueilli(second)).as("aucun BIENVENUE").isFalse();
        assertThat(premier.estOuvert()).isTrue();

        Map<String, Object> apres = ligne(d.id());
        assertThat(apres.get("VERSION")).isEqualTo(avant.get("VERSION"));
        assertThat(apres.get("HOTE")).isEqualTo("hote-premier");
        assertThat(apres.get("SESSION_ID")).isEqualTo(avant.get("SESSION_ID"));
        assertThat(apres.get("SESSION_INSTANCE")).isEqualTo(I1);
        assertThat(apres.get("DERNIER_CONTACT")).isEqualTo(avant.get("DERNIER_CONTACT"));
    }

    @Test
    void sansInstanceLaDerniereConnexionGagne() throws Exception {
        String[][] cas = {{null, null}, {I1, null}, {null, I2}};
        for (String[] c : cas) {
            Declare d = declarer();
            FauxAgent a = bonjour(d, "ha", c[0]);
            attendreAccueil(a);
            FauxAgent b = bonjour(d, "hb", c[1]);
            attendreAccueil(b);
            assertThat(a.attendreFermeture(DELAI)).as("ancienne fermée " + c[0] + "/" + c[1]).isTrue();
            assertThat(a.fermeture().getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
            assertThat(ligne(d.id()).get("HOTE")).isEqualTo("hb");
        }
    }

    @Test
    void unBonjourNeBloquePasUneSessionNonVivante() throws Exception {
        Declare d = declarer();
        FauxAgent a = bonjour(d, "ha", I1);
        attendreAccueil(a);
        vieillir(d.id(), 31);
        FauxAgent b = bonjour(d, "hb", I2);
        attendreAccueil(b);
        assertThat(ligne(d.id()).get("SESSION_INSTANCE")).isEqualTo(I2);
    }

    @Test
    void uneSessionPresqueSilencieuseEstEncoreVivante() throws Exception {
        Declare d = declarer();
        FauxAgent a = bonjour(d, "ha", I1);
        attendreAccueil(a);
        vieillir(d.id(), 5);
        FauxAgent b = bonjour(d, "hb", I2);
        attendreRefus(b);
    }

    @Test
    void sessionFermeeProprementLibereLInstance() throws Exception {
        Declare d = declarer();
        FauxAgent a = bonjour(d, "ha", I1);
        attendreAccueil(a);
        a.close();
        sonder("session libérée", () -> ligne(d.id()).get("REPLIQUE_CONNECTEE") == null);
        assertThat(ligne(d.id()).get("SESSION_INSTANCE")).isNull();
        FauxAgent b = bonjour(d, "hb", I2);
        attendreAccueil(b);
    }

    @Test
    void sessionVivanteSurUneAutreRepliqueRefuse() throws Exception {
        Declare d = declarer();
        jdbc.update("update agent set replique_connectee = 'autre-replique', session_id = 'autre-session',"
                + " session_instance = ?, dernier_contact = ?, hote = 'proxmox-1' where id = ?",
                I1, Timestamp.from(Instant.now()), d.id());
        FauxAgent refuse = bonjour(d, "h2", I2);
        attendreRefus(refuse);
        assertThat(refuse.fermeture().getReason()).contains("proxmox-1");

        FauxAgent memeInstance = bonjour(d, "h1", I1);
        attendreAccueil(memeInstance);

        jdbc.update("update agent set replique_connectee = 'autre-replique', session_id = 'autre-session',"
                + " session_instance = ?, dernier_contact = ? where id = ?",
                I1, Timestamp.from(Instant.now().minusSeconds(120)), d.id());
        FauxAgent apresSilence = bonjour(d, "h3", I2);
        attendreAccueil(apresSilence);
    }

    @Test
    void leRefusEstMarqueEtAudite() throws Exception {
        Declare d = declarer();
        FauxAgent a = bonjour(d, "ha", I1);
        attendreAccueil(a);
        attendreRefus(bonjour(d, "hote-refuse", I2));

        Map<String, Object> l = ligne(d.id());
        assertThat(l.get("CONNEXION_REFUSEE_LE")).isNotNull();
        assertThat(l.get("CONNEXION_REFUSEE_HOTE")).isEqualTo("hote-refuse");
        Timestamp premier = (Timestamp) l.get("CONNEXION_REFUSEE_LE");
        String empreinte = agents.findById(d.id()).orElseThrow().getJetonEmpreinte();

        List<Map<String, Object>> audits = jdbc.queryForList(
                "select * from audit_log where action = 'AGENT_CONNEXION_CONCURRENTE_REFUSEE' and target = ?",
                "agent " + d.nom());
        assertThat(audits).hasSize(1);
        String details = (String) audits.get(0).get("DETAILS");
        assertThat(details).contains("hote-refuse").contains("ha").doesNotContain(d.jeton()).doesNotContain(empreinte);

        TimeUnit.MILLISECONDS.sleep(50);
        attendreRefus(bonjour(d, "hote-refuse", I2));
        assertThat(jdbc.queryForObject("select count(*) from audit_log where action ="
                + " 'AGENT_CONNEXION_CONCURRENTE_REFUSEE' and target = ?", Integer.class, "agent " + d.nom()))
                .as("pas de second audit dans la minute").isEqualTo(1);
        assertThat((Timestamp) ligne(d.id()).get("CONNEXION_REFUSEE_LE")).isAfter(premier);
    }

    @Test
    void deuxBonjourSimultanesDInstancesDifferentesUnSeulGagne() throws Exception {
        for (int tour = 0; tour < 20; tour++) {
            Declare d = declarer();
            FauxAgent a = connecter(d);
            FauxAgent b = connecter(d);
            CountDownLatch depart = new CountDownLatch(1);
            Thread ta = new Thread(() -> envoyerApres(depart, a, d, I1));
            Thread tb = new Thread(() -> envoyerApres(depart, b, d, I2));
            ta.start();
            tb.start();
            depart.countDown();
            ta.join();
            tb.join();
            sonder("un refus ou un accueil de chaque côté (tour " + tour + ")",
                    () -> (accueilli(a) || a.fermeture() != null) && (accueilli(b) || b.fermeture() != null));
            FauxAgent gagnant = accueilli(a) ? a : b;
            FauxAgent perdant = gagnant == a ? b : a;
            assertThat(accueilli(perdant)).as("un seul BIENVENUE (tour " + tour + ")").isFalse();
            attendreRefus(perdant);
            assertThat(ligne(d.id()).get("SESSION_INSTANCE")).isEqualTo(gagnant == a ? I1 : I2);
            gagnant.close();
            perdant.close();
        }
    }

    private void envoyerApres(CountDownLatch depart, FauxAgent a, Declare d, String instance) {
        try {
            depart.await();
            a.envoyer(FauxAgent.bonjour(d.nom(), "1.0.0", instance));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void uneInstanceInvalideEstTraiteeCommeAbsente() throws Exception {
        Declare d = declarer();
        FauxAgent a = connecter(d);
        a.envoyerBrut("{\"type\":\"BONJOUR\",\"nom\":\"" + d.nom()
                + "\",\"version\":\"1.0.0\",\"protocole\":1,\"instance\":42}");
        attendreAccueil(a);
        assertThat(ligne(d.id()).get("SESSION_INSTANCE")).isNull();
    }

    @Test
    void leMotifTientEn123OctetsMemeAvecUnHoteLong() {
        String motif = ConnexionConcurrente.motif("é".repeat(300), "x".repeat(36));
        assertThat(motif.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(123);
        assertThat(motif).doesNotContain("�").startsWith("agent déjà connecté depuis é").endsWith("(instance xxxxxxxx)");
        assertThat(ConnexionConcurrente.motif(null, null)).isEqualTo("agent déjà connecté depuis hôte inconnu (instance inconnue)");
    }

    @Test
    void lAgentRefuseEstAnnonceAuxEcrans() throws Exception {
        Declare d = declarer();
        attendreAccueil(bonjour(d, "ha", I1));
        VUS.clear();
        attendreRefus(bonjour(d, "hb", I2));
        sonder("AGENT_UPDATED publié", () -> VUS.stream().anyMatch(
                e -> e.type() == EvenementTempsReel.Type.AGENT_UPDATED && d.id().equals(e.agentId())));
    }
}
