package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.PaquetAgentService;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.scheduler.ClockService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API du superviseur : ordre, paquet, rapport (spec supervision §4.2, §4.4, §9). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class AgentSupervisionOrdreTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired PaquetAgentService paquets;
    @Autowired ClockService horloge;
    @Autowired AuditLogRepository audit;
    @Autowired com.homelab.app.agent.SupervisionOrdre ordres;

    private record Machine(Long id, String nom, String jeton) {
    }

    private Machine machine() {
        String nom = "ord-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree c = agentService.creer(nom, null, null, "test");
        return new Machine(c.agent().getId(), nom, c.jeton());
    }

    private void etat(Machine m, String cible, MajEtat etat, long ordre) {
        Agent a = agents.findById(m.id()).orElseThrow();
        a.setVersionCible(cible);
        a.setMajEtat(etat);
        a.setMajOrdreId(ordre);
        agents.saveAndFlush(a);
    }

    private Agent relire(Machine m) {
        return agents.findById(m.id()).orElseThrow();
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
        return "7." + SEQ.incrementAndGet() + "." + (System.nanoTime() % 100000);
    }

    private static MockHttpServletRequestBuilder avec(MockHttpServletRequestBuilder b, Machine m) {
        return b.header("Authorization", "Bearer " + m.jeton());
    }

    private void rapport(Machine m, long ordre, String etape, String message, Boolean serviceActif, int statut)
            throws Exception {
        String corps = "{\"ordreId\":" + ordre + ",\"etape\":\"" + etape + "\"" + (message == null ? "" :
                ",\"message\":\"" + message + "\"") + (serviceActif == null ? "" : ",\"serviceActif\":" + serviceActif)
                + "}";
        mvc.perform(avec(post("/api/v1/agents/supervision/rapport"), m).contentType(MediaType.APPLICATION_JSON)
                .content(corps)).andExpect(status().is(statut));
    }

    @Test
    void ordreRenvoieLEtatSouhaite() throws Exception {
        String v = version();
        PaquetAgentService.PaquetVue p = paquets.deposer(jar(v), "test");
        Machine m = machine();
        etat(m, v, MajEtat.DEMANDEE, 7);
        mvc.perform(avec(get("/api/v1/agents/supervision/ordre").param("version", "1.0.0"), m))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ordreId").value(7))
                .andExpect(jsonPath("$.versionCible").value(v))
                .andExpect(jsonPath("$.paquet.version").value(v))
                .andExpect(jsonPath("$.paquet.sha256").value(p.sha256()))
                .andExpect(jsonPath("$.paquet.taille").value(p.taille()))
                .andExpect(jsonPath("$.paquet.javaMinimum").value(21))
                .andExpect(jsonPath("$.actif").value(true))
                .andExpect(jsonPath("$.desinstaller").value(false))
                .andExpect(jsonPath("$.supprimerDonnees").value(false))
                .andExpect(jsonPath("$.agentEnLigne").value(false))
                .andExpect(jsonPath("$.versionAgentEnLigne").doesNotExist());
        // préfixe court, sans version cible : paquet nul
        Machine n = machine();
        mvc.perform(avec(get("/api/v1/agents/supervision/ordre"), n)).andExpect(status().isOk())
                .andExpect(jsonPath("$.versionCible").doesNotExist())
                .andExpect(jsonPath("$.paquet").doesNotExist());
    }

    @Test
    void ordreEnregistreLeContactEtLaVersion() throws Exception {
        Machine m = machine();
        assertThat(relire(m).getSuperviseurDernierContact()).isNull();
        Instant avant = horloge.now().minusSeconds(1);
        mvc.perform(avec(get("/api/v1/agents/supervision/ordre").param("version", "2.5.0"), m))
                .andExpect(status().isOk());
        Agent a = relire(m);
        assertThat(a.getSuperviseurVersion()).isEqualTo("2.5.0");
        assertThat(a.getSuperviseurDernierContact()).isAfter(avant);
        assertThat(a.getRepliqueConnectee()).isNull(); // aucune session WebSocket requise ni créée
    }

    @Test
    void paquetTelechargeAvecSonEmpreinte() throws Exception {
        String v = version();
        byte[] contenu = jar(v);
        PaquetAgentService.PaquetVue p = paquets.deposer(contenu, "test");
        Machine m = machine();
        etat(m, v, MajEtat.DEMANDEE, 1);
        MvcResult debut = mvc.perform(avec(get("/api/v1/agents/supervision/paquets/" + v), m))
                .andExpect(request().asyncStarted()).andReturn();
        MvcResult res = mvc.perform(asyncDispatch(debut)).andExpect(status().isOk())
                .andExpect(header().string("X-Sha256", p.sha256()))
                .andExpect(header().string("Content-Type", "application/java-archive")).andReturn();
        assertThat(res.getResponse().getContentAsByteArray()).isEqualTo(contenu);
        // un paquet qui n'est pas la version cible de l'agent : 404
        String autre = version();
        paquets.deposer(jar(autre), "test");
        mvc.perform(avec(get("/api/v1/agents/supervision/paquets/" + autre), m)).andExpect(status().isNotFound());
        // aucune version cible : 404
        Machine n = machine();
        mvc.perform(avec(get("/api/v1/agents/supervision/paquets/" + v), n)).andExpect(status().isNotFound());
    }

    @Test
    void rapportFaitAvancerLEtat() throws Exception {
        Machine m = machine();
        etat(m, "9.9.9", MajEtat.DEMANDEE, 4);
        long auditAvant = audit.count();
        rapport(m, 4, "TELECHARGEMENT", "téléchargement", null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.TELECHARGEMENT);
        assertThat(relire(m).getMajMessage()).isEqualTo("téléchargement");
        rapport(m, 4, "INSTALLATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.INSTALLATION);
        rapport(m, 4, "VERIFICATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.VERIFICATION);
        rapport(m, 4, "SERVICE_ARRETE", null, null, 204);
        assertThat(relire(m).getSuperviseurServiceActif()).isFalse();
        rapport(m, 4, "SERVICE_DEMARRE", null, null, 204);
        assertThat(relire(m).getSuperviseurServiceActif()).isTrue();
        assertThat(audit.count()).isGreaterThan(auditAvant);
        // transition impossible : INSTALLATION sans demande
        Machine n = machine();
        rapport(n, 0, "INSTALLATION", null, null, 409);
        assertThat(relire(n).getMajEtat()).isEqualTo(MajEtat.AUCUNE);
        // désinstallation : exige la demande, puis pose desinstalle (demande conservée)
        rapport(m, 4, "DESINSTALLATION", null, null, 409);
        Agent a = relire(m);
        a.setDesinstallationDemandee(true);
        a.setActifSouhaite(false);
        agents.saveAndFlush(a);
        rapport(m, 4, "DESINSTALLATION", null, null, 204);
        assertThat(relire(m).isDesinstalle()).isTrue();
        assertThat(relire(m).isDesinstallationDemandee()).isTrue();
    }

    @Test
    void rapportOrdreIdPerime409() throws Exception {
        Machine m = machine();
        etat(m, "9.9.9", MajEtat.DEMANDEE, 4);
        rapport(m, 3, "TELECHARGEMENT", "x", null, 409);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        assertThat(relire(m).getMajMessage()).isNull();
    }

    @Test
    void echecConserveLeMotif() throws Exception {
        Machine m = machine();
        etat(m, "9.9.9", MajEtat.INSTALLATION, 2);
        rapport(m, 2, "ECHEC", "empreinte invalide", null, 204);
        Agent a = relire(m);
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(a.getMajMessage()).isEqualTo("empreinte invalide");
        // un échec n'est plus rapportable ensuite
        rapport(m, 2, "ECHEC", "encore", null, 409);
        // message trop long : tronqué
        Machine n = machine();
        etat(n, "9.9.9", MajEtat.INSTALLATION, 2);
        rapport(n, 2, "ECHEC", "x".repeat(900), null, 204);
        assertThat(relire(n).getMajMessage()).hasSize(512);
    }

    @Test
    void bonjourALaVersionCiblePasseReussie() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.VERIFICATION, 5);
        Agent a = relire(m);
        a.setMajMessage("en cours");
        agents.saveAndFlush(a);
        try (FauxAgent faux = FauxAgent.connecter(port, m.jeton())) {
            faux.direBonjour(m.nom(), "3.1.0");
        }
        Agent apres = relire(m);
        assertThat(apres.getMajEtat()).isEqualTo(MajEtat.REUSSIE);
        assertThat(apres.getMajMessage()).isNull();
    }

    @Test
    void bonjourAUneAutreVersionNeChangePasLEtat() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.VERIFICATION, 5);
        try (FauxAgent faux = FauxAgent.connecter(port, m.jeton())) {
            faux.direBonjour(m.nom(), "3.0.0");
        }
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.VERIFICATION);
        // bonne version mais état non concerné (DEMANDEE) : inchangé
        Machine n = machine();
        etat(n, "3.1.0", MajEtat.DEMANDEE, 5);
        try (FauxAgent faux = FauxAgent.connecter(port, n.jeton())) {
            faux.direBonjour(n.nom(), "3.1.0");
        }
        assertThat(relire(n).getMajEtat()).isEqualTo(MajEtat.DEMANDEE);
    }

    @Test
    void echecApresReussieLEmporte() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.REUSSIE, 6);
        rapport(m, 5, "ECHEC", "périmé", null, 409);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.REUSSIE);
        rapport(m, 6, "ECHEC", "retour arrière", null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(relire(m).getMajMessage()).isEqualTo("retour arrière");
    }

    private void enLigne(Machine m, String version) {
        Agent a = relire(m);
        a.setVersion(version);
        a.setRepliqueConnectee("test");
        a.setDernierContact(horloge.now());
        agents.saveAndFlush(a);
    }

    @Test
    void rapportInstallationApresBonjourPendantTelechargementPasseReussie() throws Exception {
        for (String etape : new String[] {"INSTALLATION", "VERIFICATION"}) {
            Machine m = machine();
            etat(m, "3.1.0", MajEtat.TELECHARGEMENT, 5);
            try (FauxAgent faux = FauxAgent.connecter(port, m.jeton())) {
                faux.direBonjour(m.nom(), "3.1.0");
                assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.TELECHARGEMENT);
                rapport(m, 5, etape, null, null, 204);
                assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.REUSSIE);
                if (etape.equals("INSTALLATION")) {
                    rapport(m, 5, "VERIFICATION", null, null, 204); // idempotent
                    assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.REUSSIE);
                }
            }
        }
    }

    @Test
    void rapportAgentHorsLigneResteEnVerification() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.TELECHARGEMENT, 5);
        Agent a = relire(m);
        a.setVersion("3.1.0");
        agents.saveAndFlush(a); // version connue mais jamais connecté
        rapport(m, 5, "VERIFICATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.VERIFICATION);
    }

    @Test
    void rapportAgentEnLigneAUneAutreVersionResteEnVerification() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.TELECHARGEMENT, 5);
        enLigne(m, "3.0.0");
        rapport(m, 5, "INSTALLATION", null, null, 204);
        rapport(m, 5, "VERIFICATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.VERIFICATION);
    }

    @Test
    void echecApresReussieSurvenueParRapportLEmporte() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.TELECHARGEMENT, 5);
        enLigne(m, "3.1.0");
        rapport(m, 5, "INSTALLATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.REUSSIE);
        rapport(m, 5, "ECHEC", "retour arrière", null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.ECHEC);
    }

    @Test
    void verificationApresReussieEstIdempotente() throws Exception {
        Machine m = machine();
        etat(m, "3.1.0", MajEtat.REUSSIE, 6);
        rapport(m, 6, "VERIFICATION", null, null, 204);
        assertThat(relire(m).getMajEtat()).isEqualTo(MajEtat.REUSSIE);
        rapport(m, 5, "VERIFICATION", null, null, 409);
    }

    @Test
    void agentSupprimeEnCoursDAppelEst401() {
        Machine m = machine();
        agents.deleteById(m.id());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ordres.interroger(m.id(), "1.0.0"))
                .isInstanceOf(com.homelab.app.agent.SupervisionNonAuthentifie.class);
    }

    @Test
    void ordreExposeLEtatDeMiseAJourPourChaqueEtat() throws Exception {
        for (MajEtat e : MajEtat.values()) {
            Machine m = machine();
            etat(m, e == MajEtat.AUCUNE ? null : "1.2.3", e, 3);
            mvc.perform(avec(get("/api/v1/agents/supervision/ordre"), m)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.etat").value(e.name()));
        }
    }

    @Test
    void ordreInertePourUnAgentDesinstalleJusquALaRegenerationDuJeton() throws Exception {
        String v = version();
        paquets.deposer(jar(v), "test");
        Machine m = machine();
        etat(m, v, MajEtat.DEMANDEE, 4);
        Agent a = relire(m);
        a.setDesinstalle(true);
        a.setDesinstallationDemandee(true);
        a.setActifSouhaite(false);
        agents.saveAndFlush(a);
        mvc.perform(avec(get("/api/v1/agents/supervision/ordre"), m)).andExpect(status().isOk())
                .andExpect(jsonPath("$.desinstaller").value(false))
                .andExpect(jsonPath("$.actif").value(false))
                .andExpect(jsonPath("$.etat").value("AUCUNE"))
                .andExpect(jsonPath("$.versionCible").doesNotExist())
                .andExpect(jsonPath("$.paquet").doesNotExist());

        AgentService.AgentCree neuf = agentService.regenererJeton(m.id(), "test");
        mvc.perform(avec(get("/api/v1/agents/supervision/ordre"), new Machine(m.id(), m.nom(), neuf.jeton())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actif").value(true))
                .andExpect(jsonPath("$.desinstaller").value(false))
                .andExpect(jsonPath("$.etat").value("AUCUNE"));
    }
}
