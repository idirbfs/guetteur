package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.PaquetAgentService;
import com.homelab.app.agent.SupervisionOrdre;
import com.homelab.app.agent.SupervisionSuperviseur;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.agent.protocole.MessageAgent.EtapeMaj;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AuditLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Rapports de l'agent sur la mise à jour du superviseur et détection de la réussite (spec §10). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class AgentSuperviseurRapportTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @org.springframework.boot.test.web.server.LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired SupervisionSuperviseur superviseur;
    @Autowired SupervisionOrdre ordres;
    @Autowired PaquetAgentService paquets;
    @Autowired AuditLogRepository audit;
    @Autowired JdbcTemplate jdbc;

    private record Machine(Long id, String nom, String jeton) {
    }

    private Machine machine(MajEtat etat, long ordre, String cible) {
        String nom = "rap-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree c = agentService.creer(nom, null, null, "test");
        jdbc.update("update agent set superviseur_maj_etat = ?, superviseur_maj_ordre_id = ?,"
                + " superviseur_version_cible = ? where id = ?", etat.name(), ordre, cible, c.agent().getId());
        return new Machine(c.agent().getId(), nom, c.jeton());
    }

    private Agent relire(Machine m) {
        return agents.findById(m.id()).orElseThrow();
    }

    private void rapport(Machine m, long ordre, EtapeMaj etape, String message) {
        superviseur.rapporter(m.id(), new MessageAgent.RapportMajSuperviseur(ordre, etape, message, null));
    }

    private long nbAudit(Machine m) {
        return audit.findAll().stream().filter(a -> ("agent " + m.nom()).equals(a.getTarget())
                && "UPDATE_SUPERVISOR_REPORT".equals(a.getAction())).count();
    }

    private static byte[] jar(String version) throws Exception {
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().putValue("Implementation-Version", version);
        ByteArrayOutputStream sortie = new ByteArrayOutputStream();
        try (JarOutputStream j = new JarOutputStream(sortie, mf)) {
            j.flush();
        }
        return sortie.toByteArray();
    }

    private String version() {
        return "9." + SEQ.incrementAndGet() + "." + (System.nanoTime() % 100000);
    }

    @Test
    void rapportFaitAvancerLEtat() {
        Machine m = machine(MajEtat.DEMANDEE, 3, "9.0.0");
        rapport(m, 3, EtapeMaj.TELECHARGEMENT, "dl");
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.TELECHARGEMENT);
        assertThat(relire(m).getSuperviseurMajModifieLe()).isNotNull();
        rapport(m, 3, EtapeMaj.INSTALLATION, null);
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.INSTALLATION);
        rapport(m, 3, EtapeMaj.VERIFICATION, null);
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.VERIFICATION);
        // pas de retour en arrière, l'ordre n'est jamais incrémenté, la cible AGENT n'est pas touchée
        rapport(m, 3, EtapeMaj.TELECHARGEMENT, null);
        Agent a = relire(m);
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.VERIFICATION);
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(3);
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(nbAudit(m)).isEqualTo(3);
    }

    @Test
    void ordrePerimeIgnore() {
        Machine m = machine(MajEtat.DEMANDEE, 5, "9.0.0");
        rapport(m, 4, EtapeMaj.INSTALLATION, "x");
        rapport(m, 99, EtapeMaj.ECHEC, "x");
        rapport(m, 5, EtapeMaj.TELECHARGEMENT, null);
        long avant = nbAudit(m);
        rapport(m, 4, EtapeMaj.VERIFICATION, null);
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.TELECHARGEMENT);
        assertThat(nbAudit(m)).isEqualTo(avant);
        // état AUCUNE : rien n'est accepté
        Machine n = machine(MajEtat.AUCUNE, 1, null);
        rapport(n, 1, EtapeMaj.ECHEC, "x");
        assertThat(relire(n).getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
    }

    @Test
    void echecApresReussiAccepte() {
        Machine m = machine(MajEtat.REUSSIE, 2, "9.0.0");
        rapport(m, 2, EtapeMaj.VERIFICATION, null); // idempotent
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.REUSSIE);
        assertThat(nbAudit(m)).isZero();
        rapport(m, 2, EtapeMaj.ECHEC, "x".repeat(600));
        Agent a = relire(m);
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(a.getSuperviseurMajMessage()).hasSize(512);
        // échec final : plus rien ne le modifie
        rapport(m, 2, EtapeMaj.INSTALLATION, null);
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
    }

    @Test
    void reussiteQuandLeSuperviseurAnnonceLaVersionCible() {
        Machine m = machine(MajEtat.INSTALLATION, 2, "9.1.0");
        jdbc.update("update agent set superviseur_maj_message = 'm' where id = ?", m.id());
        ordres.interroger(m.id(), "9.1.0");
        Agent a = relire(m);
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.REUSSIE);
        assertThat(a.getSuperviseurMajMessage()).isNull();
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(2);
        Machine v = machine(MajEtat.VERIFICATION, 2, "9.1.0");
        ordres.interroger(v.id(), "9.1.0");
        assertThat(relire(v).getSuperviseurMajEtat()).isEqualTo(MajEtat.REUSSIE);
    }

    @Test
    void autreVersionNeChangeRien() {
        Machine m = machine(MajEtat.INSTALLATION, 2, "9.1.0");
        ordres.interroger(m.id(), "9.0.9");
        ordres.interroger(m.id(), null);
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.INSTALLATION);
        // bonne version mais état non concerné
        Machine d = machine(MajEtat.DEMANDEE, 2, "9.1.0");
        ordres.interroger(d.id(), "9.1.0");
        assertThat(relire(d).getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        Machine t = machine(MajEtat.TELECHARGEMENT, 2, "9.1.0");
        ordres.interroger(t.id(), "9.1.0");
        assertThat(relire(t).getSuperviseurMajEtat()).isEqualTo(MajEtat.TELECHARGEMENT);
    }

    @Test
    void unAgentNeRapportePasPourUnAutre() {
        Machine a = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        Machine b = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        // l'identité est celle de la session : le rapport de A ne touche que A
        rapport(a, 1, EtapeMaj.ECHEC, "boom");
        assertThat(relire(a).getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(relire(b).getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        // un identifiant inconnu ne lève rien
        superviseur.rapporter(-1L, new MessageAgent.RapportMajSuperviseur(1, EtapeMaj.ECHEC, null, null));
        superviseur.rapporter(null, new MessageAgent.RapportMajSuperviseur(1, EtapeMaj.ECHEC, null, null));
    }

    @Test
    void paquetServiPourLesDeuxCibles() throws Exception {
        String vAgent = version();
        String vSup = version();
        byte[] cAgent = jar(vAgent);
        byte[] cSup = jar(vSup);
        paquets.deposer(cAgent, "test");
        paquets.deposer(cSup, "test");
        Machine m = machine(MajEtat.DEMANDEE, 1, vSup);
        jdbc.update("update agent set version_cible = ? where id = ?", vAgent, m.id());
        for (String v : new String[]{vAgent, vSup}) {
            MvcResult debut = mvc.perform(get("/api/v1/agents/supervision/paquets/" + v)
                    .header("Authorization", "Bearer " + m.jeton())).andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(debut)).andExpect(status().isOk());
        }
    }

    @Test
    void paquetRefuseHorsCibles404() throws Exception {
        String vSup = version();
        String autre = version();
        paquets.deposer(jar(vSup), "test");
        paquets.deposer(jar(autre), "test");
        Machine m = machine(MajEtat.DEMANDEE, 1, vSup);
        Machine n = machine(MajEtat.AUCUNE, 0, null);
        mvc.perform(get("/api/v1/agents/supervision/paquets/" + autre)
                .header("Authorization", "Bearer " + m.jeton())).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/agents/supervision/paquets/" + vSup)
                .header("Authorization", "Bearer " + n.jeton())).andExpect(status().isNotFound());
    }

    private void superviseurVersion(Machine m, String v) {
        jdbc.update("update agent set superviseur_version = ? where id = ?", v, m.id());
    }

    @Test
    void memeEtapeRepeteeUneSeuleFoisAuditeeMaisDateRafraichie() {
        Machine m = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        rapport(m, 1, EtapeMaj.INSTALLATION, "a");
        assertThat(nbAudit(m)).isEqualTo(1);
        jdbc.update("update agent set superviseur_maj_modifie_le = ? where id = ?",
                java.sql.Timestamp.from(java.time.Instant.parse("2020-01-01T00:00:00Z")), m.id());
        rapport(m, 1, EtapeMaj.INSTALLATION, "b");
        rapport(m, 1, EtapeMaj.INSTALLATION, "c");
        assertThat(nbAudit(m)).isEqualTo(1);
        Agent a = relire(m);
        assertThat(a.getSuperviseurMajModifieLe()).isAfter(java.time.Instant.parse("2021-01-01T00:00:00Z"));
        assertThat(a.getSuperviseurMajMessage()).isEqualTo("c");
    }

    @Test
    void lAuditDUnRapportNeContientPasLeMessage() {
        Machine m = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        rapport(m, 1, EtapeMaj.ECHEC, "SECRET-DU-MESSAGE");
        assertThat(audit.findAll().stream().filter(a -> "UPDATE_SUPERVISOR_REPORT".equals(a.getAction())
                && ("agent " + m.nom()).equals(a.getTarget())).toList())
                .isNotEmpty().allSatisfy(a -> assertThat(String.valueOf(a.getDetails()))
                        .doesNotContain("SECRET-DU-MESSAGE").doesNotContain(m.jeton()));
    }

    @Test
    void reussiteSurVraiChangementDeVersion() {
        Machine m = machine(MajEtat.INSTALLATION, 2, "1.4.0");
        superviseurVersion(m, "1.3.0");
        ordres.interroger(m.id(), "1.4.0");
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.REUSSIE);
    }

    @Test
    void reinstallationDeLaMemeVersionAttendLaVerification() {
        Machine m = machine(MajEtat.INSTALLATION, 2, "1.4.0");
        superviseurVersion(m, "1.4.0");
        ordres.interroger(m.id(), "1.4.0");
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.INSTALLATION);
        rapport(m, 2, EtapeMaj.VERIFICATION, null);
        ordres.interroger(m.id(), "1.4.0");
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.REUSSIE);
    }

    @Test
    void reussiteSurInterrogationNeRessuscitePasUneDemandeAnnuleeOuAbandonnee() {
        Machine m = machine(MajEtat.AUCUNE, 3, null);
        ordres.interroger(m.id(), "1.4.0");
        assertThat(relire(m).getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
        Machine e = machine(MajEtat.ECHEC, 3, "1.4.0");
        ordres.interroger(e.id(), "1.4.0");
        assertThat(relire(e).getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
    }

    @Test
    void leGestionnaireUtiliseLIdentiteDeLaSession() throws Exception {
        Machine a = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        Machine b = machine(MajEtat.DEMANDEE, 1, "9.0.0");
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        try {
            fa.envoyer(new MessageAgent.Bonjour(a.nom(), "1.0.0", 1, "21.0.5", "Linux", "hote", java.time.Instant.now(),
                    java.util.List.of(), java.util.List.of(), java.util.List.of("MAJ_SUPERVISEUR")));
            fa.attendre(MessageAgent.Bienvenue.class, java.time.Duration.ofSeconds(10));
            fa.envoyer(new MessageAgent.RapportMajSuperviseur(1, EtapeMaj.ECHEC, "boom", null));
            long fin = System.nanoTime() + 10_000_000_000L;
            while (relire(a).getSuperviseurMajEtat() != MajEtat.ECHEC && System.nanoTime() < fin) {
                Thread.sleep(20);
            }
        } finally {
            fa.close();
        }
        assertThat(relire(a).getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(relire(b).getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
    }
}
