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
        job.setChainId(JobsDeTest.chaineDe(chains, app));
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
        // la suspension vient de la vidange de la mise à jour (levée à sa fin), pas de la désactivation refusée
        assertThat(relire(id).isSuspenduParVidange()).isTrue();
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
        // un paquet 99.x garantit d'être le plus récent de la base de test (contexte H2 partagé : tout est nettoyé)
        AgentPaquet p = new AgentPaquet();
        p.setVersion("99." + SEQ.incrementAndGet() + ".0");
        p.setSha256("b".repeat(64));
        p.setTaille(10);
        p.setJavaMinimum(21);
        p.setCreePar("test");
        p.setCreeLe(horloge.now());
        paquets.saveAndFlush(p);

        Long ancien = agent(false);
        Long jour = agent(false);
        Long inconnu = agent(false);
        try {
            Agent a = relire(ancien);
            a.setVersion("1.0.0");
            agents.saveAndFlush(a);
            Agent b = relire(jour);
            b.setVersion(p.getVersion());
            agents.saveAndFlush(b);

            assertThat(vue(ancien).versionDisponible()).isEqualTo(p.getVersion());
            assertThat(vue(jour).versionDisponible()).isNull();
            assertThat(vue(inconnu).versionDisponible()).isEqualTo(p.getVersion());
            // superviseur : version inconnue = paquet le plus récent ; ancienne = idem ; à jour = nul
            assertThat(vue(inconnu).superviseurVersionDisponible()).isEqualTo(p.getVersion());
            Agent c = relire(ancien);
            c.setSuperviseurVersion("1.0.0");
            agents.saveAndFlush(c);
            assertThat(vue(ancien).superviseurVersionDisponible()).isEqualTo(p.getVersion());
            c = relire(ancien);
            c.setSuperviseurVersion(p.getVersion());
            agents.saveAndFlush(c);
            assertThat(vue(ancien).superviseurVersionDisponible()).isNull();
        } finally {
            for (Long id : List.of(ancien, jour, inconnu)) {
                agentService.supprimer(id, "test");
            }
            paquets.delete(paquets.findByVersion(p.getVersion()).orElseThrow());
        }
    }

    @Test
    void projectionPourJobWriteNExposePasLaSupervision() {
        var composants = java.util.Arrays.stream(com.homelab.app.web.AgentController.AgentChoix.class
                .getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
        assertThat(composants).containsExactly("id", "nom", "etat", "suspendu");
    }

    private long lignesAudit(Long id, String action) {
        String cible = "agent " + relire(id).getNom();
        return audit.findAll().stream().filter(l -> cible.equals(l.getTarget()) && action.equals(l.getAction())).count();
    }

    @Test
    void miseAJourBloqueeSeDebloqueParAbandon() {
        Long id = agent(true);
        supervision.demanderMiseAJour(id, paquet(), "op");
        jdbcEtat(id, MajEtat.TELECHARGEMENT);
        Agent bloquee = relire(id);
        bloquee.setMajModifieLe(horloge.now());
        agents.saveAndFlush(bloquee);
        // le superviseur meurt : annuler, désactiver, désinstaller, nouvelle demande : tout est refusé
        presence(id, horloge.now().minusSeconds(600));
        assertThatThrownBy(() -> supervision.annulerMiseAJour(id, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.demanderMiseAJour(id, paquet(), "op")).isInstanceOf(ConflictException.class);
        long ordre = relire(id).getMajOrdreId();
        String cible = relire(id).getVersionCible();

        supervision.abandonnerMiseAJour(id, "alice");

        Agent a = relire(id);
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(a.getMajMessage()).isEqualTo("abandonnée par alice");
        assertThat(a.getMajOrdreId()).isEqualTo(ordre + 1);
        assertThat(a.getVersionCible()).isEqualTo(cible);
        assertThat(audit.findAll().stream().filter(l -> ("agent " + a.getNom()).equals(l.getTarget())
                && "UPDATE_AGENT_VERSION".equals(l.getAction()))
                .anyMatch(l -> l.getDetails().contains("abandonnée"))).isTrue();

        // le superviseur revient : désactiver puis une nouvelle mise à jour sont de nouveau possibles
        presence(id, horloge.now().minusSeconds(5));
        supervision.desactiver(id, false, "op");
        supervision.activer(id, "op");
        supervision.demanderMiseAJour(id, paquet(), "op");
        assertThat(relire(id).getMajEtat()).isEqualTo(MajEtat.DEMANDEE);
    }

    @Test
    void abandonRefuseSiSuperviseurPresentEtRapportRecent() {
        Long id = agent(true);
        supervision.demanderMiseAJour(id, paquet(), "op");
        // DEMANDEE : rien de commencé
        assertThatThrownBy(() -> supervision.abandonnerMiseAJour(id, "op")).isInstanceOf(ConflictException.class);
        Agent a = relire(id);
        a.setMajEtat(MajEtat.INSTALLATION);
        a.setMajModifieLe(horloge.now().minusSeconds(60));
        agents.saveAndFlush(a);
        long ordre = relire(id).getMajOrdreId();

        assertThatThrownBy(() -> supervision.abandonnerMiseAJour(id, "op"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("15 minutes");
        assertThat(relire(id).getMajEtat()).isEqualTo(MajEtat.INSTALLATION);
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);

        // superviseur présent mais muet depuis plus de 15 minutes : permis
        a = relire(id);
        a.setMajModifieLe(horloge.now().minusSeconds(16 * 60));
        agents.saveAndFlush(a);
        supervision.abandonnerMiseAJour(id, "op");
        assertThat(relire(id).getMajEtat()).isEqualTo(MajEtat.ECHEC);
    }

    @Test
    void activerAnnuleUneDesinstallationSansSuperviseur() {
        Long id = agent(true);
        supervision.desinstaller(id, false, false, "op");
        presence(id, horloge.now().minusSeconds(600));
        long ordre = relire(id).getMajOrdreId();

        supervision.activer(id, "op");

        Agent a = relire(id);
        assertThat(a.isDesinstallationDemandee()).isFalse();
        assertThat(a.isActifSouhaite()).isTrue();
        assertThat(a.isSuspendu()).isFalse();
        assertThat(a.getMajOrdreId()).isEqualTo(ordre + 1);
    }

    @Test
    void activerAnnuleUneDesactivationSansSuperviseurMaisPasUnAgentDesinstalle() {
        Long id = agent(true);
        supervision.desactiver(id, false, "op");
        presence(id, horloge.now().minusSeconds(600));
        supervision.activer(id, "op");
        assertThat(relire(id).isActifSouhaite()).isTrue();

        Agent a = relire(id);
        a.setDesinstalle(true);
        a.setActifSouhaite(false);
        agents.saveAndFlush(a);
        assertThatThrownBy(() -> supervision.activer(id, "op")).isInstanceOf(ConflictException.class);
    }

    @Test
    void activerPendantUneMiseAJour409SansBumper() {
        Long id = agent(true);
        supervision.demanderMiseAJour(id, paquet(), "op");
        Agent a = relire(id);
        a.setActifSouhaite(false); // cas anormal : état désactivé mais mise à jour en cours
        agents.saveAndFlush(a);
        long ordre = relire(id).getMajOrdreId();
        assertThatThrownBy(() -> supervision.activer(id, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
        assertThat(relire(id).isActifSouhaite()).isFalse();
    }

    @Test
    void activerSurUnAgentDejaActifNeChangeRien() {
        Long id = agent(true);
        long ordre = relire(id).getMajOrdreId();
        supervision.activer(id, "op");
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
        assertThat(lignesAudit(id, "ENABLE_AGENT")).isZero();
    }

    @Test
    void desactiverDejaDesactiveNeChangeRien() {
        Long id = agent(true);
        supervision.desactiver(id, false, "op");
        long ordre = relire(id).getMajOrdreId();
        Agent retour = supervision.desactiver(id, false, "op");
        assertThat(retour.isActifSouhaite()).isFalse();
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
        assertThat(lignesAudit(id, "DISABLE_AGENT")).isEqualTo(1);
    }

    @Test
    void desinstallerDeuxFoisEstIdempotentSiMemeOptionSinon409() {
        Long id = agent(true);
        supervision.desinstaller(id, false, true, "op");
        long ordre = relire(id).getMajOrdreId();

        supervision.desinstaller(id, false, true, "op");
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
        assertThat(lignesAudit(id, "UNINSTALL_AGENT")).isEqualTo(1);

        assertThatThrownBy(() -> supervision.desinstaller(id, false, false, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).isSupprimerDonnees()).isTrue();
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
    }

    @Test
    void superviseurAbsentRefuseDesactiverEtDesinstaller() {
        Long id = agent(false);
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.desinstaller(id, false, false, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(id).isActifSouhaite()).isTrue();
        assertThat(relire(id).isDesinstallationDemandee()).isFalse();
    }

    @Test
    void agentDesinstalleRefuseDesactiverEtDesinstaller() {
        Long id = agent(true);
        supervision.desinstaller(id, false, false, "op");
        Agent a = relire(id);
        a.setDesinstalle(true);
        agents.saveAndFlush(a);
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> supervision.desinstaller(id, false, false, "op")).isInstanceOf(ConflictException.class);
    }

    @Test
    void miseAJourSurAgentDesactive409() {
        Long id = agent(true);
        supervision.desactiver(id, false, "op");
        String v = paquet();
        assertThatThrownBy(() -> supervision.demanderMiseAJour(id, v, "op"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("activer");
        assertThat(relire(id).getVersionCible()).isNull();
    }

    @Test
    void reprendreUnAgentDesactiveOuEnCoursDeDesinstallation409() {
        Long desactive = agent(true);
        supervision.desactiver(desactive, false, "op");
        assertThatThrownBy(() -> agentService.reprendre(desactive, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(desactive).isSuspendu()).isTrue();

        Long desinstalle = agent(true);
        supervision.desinstaller(desinstalle, false, false, "op");
        assertThatThrownBy(() -> agentService.reprendre(desinstalle, "op")).isInstanceOf(ConflictException.class);
        assertThat(relire(desinstalle).isSuspendu()).isTrue();

        supervision.activer(desactive, "op");
        assertThat(relire(desactive).isSuspendu()).isFalse();
    }

    @Test
    void regenererLeJetonReinitialiseUnAgentDesinstalle() {
        Long id = agent(true);
        supervision.desinstaller(id, false, true, "op");
        Agent a = relire(id);
        a.setDesinstalle(true);
        a.setVersionCible("3.3.3");
        a.setMajEtat(MajEtat.ECHEC);
        a.setMajMessage("x");
        agents.saveAndFlush(a);
        long ordre = relire(id).getMajOrdreId();

        AgentService.AgentCree c = agentService.regenererJeton(id, "op");

        Agent n = relire(id);
        assertThat(n.isDesinstalle()).isFalse();
        assertThat(n.isDesinstallationDemandee()).isFalse();
        assertThat(n.isSupprimerDonnees()).isFalse();
        assertThat(n.isActifSouhaite()).isTrue();
        assertThat(n.isSuspendu()).isFalse();
        assertThat(n.getVersionCible()).isNull();
        assertThat(n.getMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(n.getMajMessage()).isNull();
        assertThat(n.getMajOrdreId()).isEqualTo(ordre + 1);
        assertThat(c.agent().isDesinstalle()).isFalse();
        var ligne = audit.findAll().stream().filter(l -> ("agent " + n.getNom()).equals(l.getTarget())
                && "REGENERATE_AGENT_TOKEN".equals(l.getAction())).findFirst().orElseThrow();
        assertThat(ligne.getDetails()).contains("supervision").doesNotContain(c.jeton());
    }

    @Test
    void regenererLeJetonNeToucheAPasLaSupervisionDUnAgentOrdinaire() {
        Long id = agent(true);
        supervision.demanderMiseAJour(id, paquet(), "op");
        long ordre = relire(id).getMajOrdreId();
        agentService.regenererJeton(id, "op");
        assertThat(relire(id).getMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        assertThat(relire(id).getMajOrdreId()).isEqualTo(ordre);
    }

    @Test
    void laPlusHauteVersionIgnoreLesAgentsDesinstalles() {
        Long id = agent(false);
        Agent a = relire(id);
        a.setVersion("9998.0.0");
        agents.saveAndFlush(a);
        try {
            assertThat(agentService.plusHauteVersion()).isEqualTo("9998.0.0");
            a = relire(id);
            a.setDesinstalle(true);
            agents.saveAndFlush(a);
            assertThat(agentService.plusHauteVersion()).isNotEqualTo("9998.0.0");
        } finally {
            agentService.supprimer(id, "test");
        }
    }
}
