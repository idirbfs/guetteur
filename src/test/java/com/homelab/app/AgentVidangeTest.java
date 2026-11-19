package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.SupervisionAgents;
import com.homelab.app.agent.SupervisionOrdre;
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
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Vidange d'un agent avant une mise à jour ou une désactivation (spec arrêt propre §3). */
@SpringBootTest
class AgentVidangeTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired SupervisionAgents supervision;
    @Autowired SupervisionOrdre ordres;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentPaquetRepository paquets;
    @Autowired ClockService horloge;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.homelab.app.agent.VidangeAgents vidangeAgents;

    @Test
    void laMiseAJourAttendLaFinDesRunsPuisLeveLaSuspension() {
        Long id = agent();
        Run enCours = runRemis(id);
        String v = paquet();

        supervision.demanderMiseAJour(id, v, "op");

        Agent a = relire(id);
        assertThat(a.isSuspendu()).as("plus aucune remise pendant la vidange").isTrue();
        assertThat(a.getVidangeDepuis()).isNotNull();
        assertThat(a.isSuspenduParVidange()).isTrue();
        // un run tourne : l'ordre servi au superviseur ne contient pas encore la mise à jour
        SupervisionOrdre.OrdreVue ordre = ordres.etat(a, "1.0.0");
        assertThat(ordre.etat()).isEqualTo(MajEtat.AUCUNE.name());
        assertThat(ordre.paquet()).isNull();
        assertThat(ordre.actif()).isTrue();

        terminer(enCours);
        ordre = ordres.etat(relire(id), "1.0.0");
        assertThat(ordre.etat()).as("runs terminés : la mise à jour est livrée").isEqualTo(MajEtat.DEMANDEE.name());
        assertThat(ordre.versionCible()).isEqualTo(v);
        assertThat(relire(id).isSuspendu()).as("pendant la mise à jour, toujours suspendu").isTrue();

        // mise à jour réussie : la vidange se termine et la suspension qu'elle avait posée est levée
        jdbc.update("update agent set maj_etat = ? where id = ?", MajEtat.REUSSIE.name(), id);
        ordres.etat(relire(id), "1.0.0");
        a = relire(id);
        assertThat(a.isSuspendu()).isFalse();
        assertThat(a.getVidangeDepuis()).isNull();
    }

    @Test
    void uneSuspensionManuelleSurvitALaMiseAJour() {
        Long id = agent();
        agentService.suspendre(id, "op");

        supervision.demanderMiseAJour(id, paquet(), "op");
        assertThat(relire(id).isSuspenduParVidange()).isFalse();
        jdbc.update("update agent set maj_etat = ? where id = ?", MajEtat.REUSSIE.name(), id);
        ordres.etat(relire(id), "1.0.0");

        assertThat(relire(id).isSuspendu()).as("suspendu par l'opérateur avant la vidange").isTrue();
        assertThat(relire(id).getVidangeDepuis()).isNull();
    }

    @Test
    void lAnnulationDeLaMiseAJourLeveLaSuspensionDeLaVidange() {
        Long id = agent();
        runRemis(id);
        supervision.demanderMiseAJour(id, paquet(), "op");

        supervision.annulerMiseAJour(id, "op");

        assertThat(relire(id).isSuspendu()).isFalse();
        assertThat(relire(id).getVidangeDepuis()).isNull();
    }

    @Test
    void laDesactivationAvecVidangeAttendLaFinDesRuns() {
        Long id = agent();
        Run enCours = runRemis(id);
        // sans vidange ni forcer : 409 comme avant
        assertThatThrownBy(() -> supervision.desactiver(id, false, "op")).isInstanceOf(ConflictException.class);

        supervision.desactiver(id, false, true, "op");

        Agent a = relire(id);
        assertThat(a.isActifSouhaite()).isFalse();
        assertThat(a.isSuspendu()).isTrue();
        assertThat(ordres.etat(a, "1.0.0").actif()).as("le service de l'agent reste actif tant qu'un run tourne").isTrue();

        terminer(enCours);
        assertThat(ordres.etat(relire(id), "1.0.0").actif()).as("runs terminés : arrêt livré").isFalse();
        assertThat(relire(id).isSuspendu()).as("une désactivation garde la suspension").isTrue();
        assertThat(relire(id).getVidangeDepuis()).isNull();
    }

    @Test
    void sansRunLaDesactivationAvecVidangeEstImmediate() {
        Long id = agent();
        supervision.desactiver(id, false, true, "op");
        assertThat(relire(id).getVidangeDepuis()).isNull();
        assertThat(ordres.etat(relire(id), "1.0.0").actif()).isFalse();
    }

    @Test
    void lArretDeLAgentLeSuspendEtSonRetourLeReprend() {
        Long id = agent();

        vidangeAgents.parAgent(id); // message VIDANGE (systemctl stop/restart)
        Agent a = relire(id);
        assertThat(a.isSuspendu()).isTrue();
        assertThat(a.getVidangeDepuis()).isNotNull();

        vidangeAgents.auBonjour(id, true); // reconnexion pendant l'arrêt : toujours en vidange
        assertThat(relire(id).isSuspendu()).isTrue();

        vidangeAgents.auBonjour(id, false); // redémarré
        assertThat(relire(id).isSuspendu()).isFalse();
        assertThat(relire(id).getVidangeDepuis()).isNull();
    }

    @Test
    void leRetourDeLAgentNeLeveNiUneMiseAJourEnCoursNiUneDesactivation() {
        Long maj = agent();
        supervision.demanderMiseAJour(maj, paquet(), "op");
        vidangeAgents.auBonjour(maj, false);
        assertThat(relire(maj).isSuspendu()).as("mise à jour DEMANDEE : la vidange continue").isTrue();

        Long desactive = agent();
        runRemis(desactive);
        supervision.desactiver(desactive, false, true, "op");
        vidangeAgents.auBonjour(desactive, false);
        assertThat(relire(desactive).isSuspendu()).isTrue();
    }

    @Test
    void protocoleVidange() {
        var codec = com.homelab.app.agent.protocole.CodecMessages.class;
        assertThat(com.homelab.app.agent.protocole.CodecMessages.lire("{\"type\":\"VIDANGE\"}"))
                .isInstanceOf(com.homelab.app.agent.protocole.MessageAgent.Vidange.class);
        var b = (com.homelab.app.agent.protocole.MessageAgent.Bonjour) com.homelab.app.agent.protocole.CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"a\",\"version\":\"1\",\"protocole\":1,\"enCours\":[],"
                        + "\"resultats\":[],\"vidange\":true}");
        assertThat(b.vidange()).isTrue();
        var sans = (com.homelab.app.agent.protocole.MessageAgent.Bonjour) com.homelab.app.agent.protocole.CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"a\",\"version\":\"1\",\"protocole\":1,\"enCours\":[],\"resultats\":[]}");
        assertThat(sans.vidange()).isFalse();
        assertThat(codec).isNotNull();
    }

    // ------------------------------------------------------------------ fixtures

    private Long agent() {
        Agent a = agentService.creer("vid-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test").agent();
        Agent lu = relire(a.getId());
        lu.setSuperviseurVersion("1.0.0");
        lu.setSuperviseurDernierContact(horloge.now().minusSeconds(5));
        agents.saveAndFlush(lu);
        return a.getId();
    }

    private String paquet() {
        String v = "8." + SEQ.incrementAndGet() + "." + (System.nanoTime() % 100000);
        AgentPaquet p = new AgentPaquet();
        p.setVersion(v);
        p.setSha256("b".repeat(64));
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

    private void terminer(Run r) {
        jdbc.update("update run set status = 'DONE_OK', ended_at = current_timestamp where id = ?", r.getId());
    }

    private Run runRemis(Long agentId) {
        Application app = new Application();
        app.setCode("VID" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App vidange");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-vid-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/x.sh\"}");
        job.setAgent(relire(agentId));
        job = jobs.save(job);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("chaine-vid-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        c = chains.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        s.setOrderHint(1);
        s = steps.save(s);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2038, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(job);
        r.setStatus(RunStatus.RUNNING);
        r.setAttempt(0);
        r.setAgent(relire(agentId));
        r.setLancementId(UUID.randomUUID().toString());
        r.setRemisLe(horloge.now());
        return runs.saveAndFlush(r);
    }
}
