package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.SupervisionAgents;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AgentPaquet;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import com.homelab.app.web.SupervisionAdminController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Demandes de l'administrateur sur un agent (spec supervision §4.3-§4.6 et §9). */
@SpringBootTest
class AgentSupervisionAdminTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired SupervisionAgents supervision;
    @Autowired SupervisionAdminController controleur;
    @Autowired com.homelab.app.web.AgentController agentController;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentPaquetRepository paquets;
    @Autowired ClockService horloge;
    @Autowired AuditLogRepository audit;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private Long agent(boolean superviseurPresent) {
        Agent a = agentService.creer("sup-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test").agent();
        if (superviseurPresent) {
            presence(a.getId(), horloge.now().minusSeconds(10));
        }
        return a.getId();
    }

    private void presence(Long id, Instant contact) {
        Agent a = agents.findById(id).orElseThrow();
        a.setSuperviseurVersion("1.0.0");
        a.setSuperviseurDernierContact(contact);
        agents.saveAndFlush(a);
    }

    private String paquet() {
        String v = "9." + SEQ.incrementAndGet() + "." + (System.nanoTime() % 100000);
        AgentPaquet p = new AgentPaquet();
        p.setVersion(v);
        p.setSha256("a".repeat(64));
        p.setTaille(10);
        p.setJavaMinimum(21);
        p.setCreePar("test");
        p.setCreeLe(horloge.now());
        paquets.saveAndFlush(p);
        return v;
    }

    private Agent relire(Long id) {
        return agents.findById(id).orElseThrow();
    }

    private void runRemis(Long agentId) {
        runRemis(agentId, RunStatus.RUNNING);
    }

    private void runRemis(Long agentId, RunStatus statut) {
        Application app = new Application();
        app.setCode("SUP" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App supervision");
        app = applications.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("job-sup-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/x.sh\"}");
        job.setAgent(relire(agentId));
        job = jobs.save(job);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("chaine-sup-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        c = chains.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        s.setOrderHint(1);
        s = steps.save(s);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2037, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(0);
        r.setAgent(relire(agentId));
        r.setLancementId(UUID.randomUUID().toString());
        r.setRemisLe(horloge.now());
        runs.saveAndFlush(r);
    }

    @Test
    void miseAJourPoseLaVersionCible() {
        Long id = agent(true);
        String v = paquet();
        long avant = relire(id).getMajOrdreId();

        supervision.demanderMiseAJour(id, v, "op");

        Agent a = relire(id);
        assertThat(a.getVersionCible()).isEqualTo(v);
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        assertThat(a.getMajOrdreId()).isEqualTo(avant + 1);
    }

    @Test
    void miseAJourRefuseeSansSuperviseurRecent() {
        Long absent = agent(false);
        Long perime = agent(true);
        presence(perime, horloge.now().minusSeconds(300));
        String v = paquet();
        assertThatThrownBy(() -> supervision.demanderMiseAJour(absent, v, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.demanderMiseAJour(perime, v, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(absent).getMajEtat()).isEqualTo(MajEtat.AUCUNE);
    }

    @Test
    void miseAJourVersionInconnue404() {
        Long id = agent(true);
        assertThatThrownBy(() -> supervision.demanderMiseAJour(id, "0.0.0-inconnue", "op"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void nouvelleDemandeRemplaceUneDemandeNonCommencee() {
        Long id = agent(true);
        String v1 = paquet();
        String v2 = paquet();
        supervision.demanderMiseAJour(id, v1, "op");
        long ordre = relire(id).getMajOrdreId();
        supervision.demanderMiseAJour(id, v2, "op");
        assertThat(relire(id).getVersionCible()).isEqualTo(v2);
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre + 1);

        // une mise à jour commencée n'est plus remplacée
        jdbcEtat(id, MajEtat.TELECHARGEMENT);
        assertThatThrownBy(() -> supervision.demanderMiseAJour(id, v1, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).getVersionCible()).isEqualTo(v2);
    }

    private void jdbcEtat(Long id, MajEtat etat) {
        Agent a = relire(id);
        a.setMajEtat(etat);
        agents.saveAndFlush(a);
    }

    @Test
    void desactiverPendantUneMiseAJour409() {
        Long id = agent(true);
        supervision.demanderMiseAJour(id, paquet(), "op");
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.desinstaller(id, true, false, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).isActifSouhaite()).isTrue();
        assertThat(relire(id).isSuspendu()).isFalse();
    }

    @Test
    void desactiverAvecRunActifSansForcer409EtSuspensionLevee() {
        Long id = agent(true);
        runRemis(id);
        long ordre = relire(id).getMajOrdreId();

        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);

        Agent a = relire(id);
        assertThat(a.isSuspendu()).isFalse();
        assertThat(a.isActifSouhaite()).isTrue();
        assertThat(a.getMajOrdreId()).isEqualTo(ordre);
    }

    @Test
    void desactiverForcerPoseActifSouhaiteFaux() {
        Long id = agent(true);
        runRemis(id);
        long ordre = relire(id).getMajOrdreId();

        supervision.desactiver(id, true, "op");

        Agent a = relire(id);
        assertThat(a.isActifSouhaite()).isFalse();
        assertThat(a.isSuspendu()).isTrue();
        assertThat(a.getMajOrdreId()).isEqualTo(ordre + 1);
    }

    @Test
    void activerRetabliEtAnnuleUneDesinstallation() {
        Long id = agent(true);
        supervision.desinstaller(id, false, false, "op");
        Agent a = relire(id);
        assertThat(a.isDesinstallationDemandee()).isTrue();
        assertThat(a.isActifSouhaite()).isFalse();
        long ordre = a.getMajOrdreId();

        supervision.activer(id, "op");

        a = relire(id);
        assertThat(a.isDesinstallationDemandee()).isFalse();
        assertThat(a.isActifSouhaite()).isTrue();
        assertThat(a.isSuspendu()).isFalse();
        assertThat(a.getMajOrdreId()).isEqualTo(ordre + 1);
    }

    @Test
    void selectionMultipleSauteLesAgentsAbsents() {
        Long present = agent(true);
        Long absent = agent(false);
        String v = paquet();

        List<SupervisionAdminController.ResultatMiseAJour> r = controleur.miseAJourMultiple(
                new SupervisionAdminController.MiseAJourMultipleRequest(List.of(present, absent), v), "op");

        assertThat(r).hasSize(2);
        assertThat(r.get(0).id()).isEqualTo(present);
        assertThat(r.get(0).ok()).isTrue();
        assertThat(r.get(1).id()).isEqualTo(absent);
        assertThat(r.get(1).ok()).isFalse();
        assertThat(r.get(1).motif()).isNotBlank();
        assertThat(relire(present).getVersionCible()).isEqualTo(v);
        assertThat(relire(absent).getVersionCible()).isNull();
    }

    @Test
    void auditSansJeton() {
        Long id = agent(true);
        Agent a = relire(id);
        supervision.demanderMiseAJour(id, paquet(), "op");
        supervision.annulerMiseAJour(id, "op");
        supervision.desactiver(id, false, "op");
        supervision.activer(id, "op");
        supervision.desinstaller(id, false, false, "op");

        var lignes = audit.findAll().stream().filter(l -> ("agent " + a.getNom()).equals(l.getTarget())).toList();
        assertThat(lignes.stream().map(l -> l.getAction()).toList()).contains("UPDATE_AGENT_VERSION",
                "DISABLE_AGENT", "ENABLE_AGENT", "UNINSTALL_AGENT");
        for (var l : lignes) {
            assertThat(String.valueOf(l.getDetails())).doesNotContain(a.getJetonEmpreinte());
            assertThat(String.valueOf(l.getDetails()).toLowerCase()).doesNotContain("jeton ").doesNotContain("token");
        }
    }

    @Test
    void runEnAttenteDeNouvelEssaiNeBloquePasLaDesactivation() {
        Long id = agent(true);
        runRemis(id, RunStatus.PENDING); // remis puis replacé PENDING pour un nouvel essai
        supervision.desactiver(id, false, "op");
        assertThat(relire(id).isActifSouhaite()).isFalse();
    }

    @Test
    void activerLaisseUneSuspensionManuelle() {
        Long id = agent(true);
        agentService.suspendre(id, "op");
        supervision.activer(id, "op");
        assertThat(relire(id).isSuspendu()).isTrue();
        assertThat(relire(id).isActifSouhaite()).isTrue();
    }

    @Test
    void desactiverAvecDesinstallationDemandee409() {
        Long id = agent(true);
        supervision.desinstaller(id, false, false, "op");
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).isDesinstallationDemandee()).isTrue();
    }

    @Test
    void desinstallerAvecSuppressionDesDonneesPuisActiverRemetAFaux() {
        Long id = agent(true);
        supervision.desinstaller(id, false, true, "op");
        assertThat(relire(id).isSupprimerDonnees()).isTrue();
        var l = audit.findAll().stream().filter(x -> ("agent " + relire(id).getNom()).equals(x.getTarget())
                && "UNINSTALL_AGENT".equals(x.getAction())).findFirst().orElseThrow();
        assertThat(l.getDetails()).contains("suppression des données");
        supervision.activer(id, "op");
        assertThat(relire(id).isSupprimerDonnees()).isFalse();
    }

    private com.homelab.app.web.AgentController.AgentView vue(Long id) {
        return agentController.detail(id).agent();
    }

    @Test
    void vueExposeLEtatDeMiseAJour() {
        Long id = agent(true);
        Agent a = relire(id);
        a.setMajEtat(com.homelab.app.agent.MajEtat.ECHEC);
        a.setMajMessage("checksum invalide");
        a.setVersionCible("9.9.9");
        a.setActifSouhaite(false);
        a.setSuperviseurServiceActif(Boolean.TRUE);
        agents.saveAndFlush(a);

        var v = vue(id);
        assertThat(v.superviseurPresent()).isTrue();
        assertThat(v.superviseurVersion()).isEqualTo("1.0.0");
        assertThat(v.majEtat()).isEqualTo(com.homelab.app.agent.MajEtat.ECHEC);
        assertThat(v.majMessage()).isEqualTo("checksum invalide");
        assertThat(v.versionCible()).isEqualTo("9.9.9");
        assertThat(v.actifSouhaite()).isFalse();
        assertThat(v.desinstalle()).isFalse();
        assertThat(v.desinstallationDemandee()).isFalse();
        assertThat(v.serviceActif()).isTrue();
        var liste = agentController.liste().stream()
                .map(o -> (com.homelab.app.web.AgentController.AgentView) o)
                .filter(x -> x.id().equals(id)).findFirst().orElseThrow();
        assertThat(liste.majEtat()).isEqualTo(com.homelab.app.agent.MajEtat.ECHEC);

        presence(id, horloge.now().minusSeconds(600));
        assertThat(vue(id).superviseurPresent()).isFalse();
    }

    @Test
    void versionDisponibleSeulementSiPlusRecente() {
        String plusRecente = paquet();
        // un paquet 99.x garantit d'être le plus récent de la base de test
        AgentPaquet p = new AgentPaquet();
        p.setVersion("99." + SEQ.incrementAndGet() + ".0");
        p.setSha256("b".repeat(64));
        p.setTaille(10);
        p.setJavaMinimum(21);
        p.setCreePar("test");
        p.setCreeLe(horloge.now());
        paquets.saveAndFlush(p);

        Long ancien = agent(false);
        Agent a = relire(ancien);
        a.setVersion("1.0.0");
        agents.saveAndFlush(a);
        Long jour = agent(false);
        Agent b = relire(jour);
        b.setVersion(p.getVersion());
        agents.saveAndFlush(b);
        Long inconnu = agent(false);

        assertThat(vue(ancien).versionDisponible()).isEqualTo(p.getVersion());
        assertThat(vue(jour).versionDisponible()).isNull();
        assertThat(vue(inconnu).versionDisponible()).isEqualTo(p.getVersion());
        assertThat(plusRecente).isNotNull();
    }

    @Test
    void projectionPourJobWriteNExposePasLaSupervision() {
        var composants = java.util.Arrays.stream(com.homelab.app.web.AgentController.AgentChoix.class
                .getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
        assertThat(composants).containsExactly("id", "nom", "etat", "suspendu");
    }
}
