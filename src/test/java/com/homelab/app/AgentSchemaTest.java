package com.homelab.app;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AgentOrdreEnAttente;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentOrdreEnAttenteRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Schéma V13 : agents d'exécution distants, type de job AGENT, colonnes d'agent des runs, requêtes de remise. */
@SpringBootTest
class AgentSchemaTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired AgentRepository agentRepository;
    @Autowired AgentOrdreEnAttenteRepository ordreRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired TransactionTemplate transaction;
    @Autowired ObjectMapper json;

    private Agent agent(String prefixe) {
        Agent a = new Agent();
        a.setNom(prefixe + "-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        a.setJetonEmpreinte(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        return agentRepository.save(a);
    }

    private Application application() {
        Application app = new Application();
        app.setCode("AGT" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App agents");
        return applicationRepository.save(app);
    }

    private Job jobAgent(Application app, Agent agent) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-agent-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setAgent(agent);
        return jobRepository.save(job);
    }

    private Production production(Application app, ProductionStatus statut, int jourDeLAnnee) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-agent-" + SEQ.incrementAndGet());
        chain = chainRepository.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.ofYearDay(2031, jourDeLAnnee));
        p.setStatus(statut);
        return productionRepository.save(p);
    }

    private Run run(Production production, Job job, RunStatus statut, Instant prochainEssai) {
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(statut);
        r.setNextAttemptAt(prochainEssai);
        return runRepository.save(r);
    }

    @Test
    void unAgentSePersisteEtSeRetrouveParEmpreinte() {
        Agent a = new Agent();
        a.setNom("agent-empreinte-" + System.nanoTime());
        a.setDescription("serveur de test");
        String empreinte = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        a.setJetonEmpreinte(empreinte);
        agentRepository.save(a);

        Agent relu = agentRepository.findByJetonEmpreinte(empreinte).orElseThrow();
        assertThat(relu.getId()).isEqualTo(a.getId());
        assertThat(relu.getNom()).isEqualTo(a.getNom());
        assertThat(relu.getDescription()).isEqualTo("serveur de test");
        assertThat(relu.isSuspendu()).isFalse();
        assertThat(relu.getRunsMax()).isEqualTo(10);
        assertThat(relu.getCreeLe()).isNotNull();
        assertThat(relu.getRepliqueConnectee()).isNull();
        assertThat(agentRepository.findByNom(a.getNom())).get().extracting(Agent::getId).isEqualTo(a.getId());
        assertThat(agentRepository.findByJetonEmpreinte("inconnue")).isEmpty();
        assertThat(agentRepository.findByNom("inconnu-" + System.nanoTime())).isEmpty();
    }

    @Test
    void unNomOuUneEmpreinteNeSePartagentPas() {
        Agent a = agent("agent-unique");
        Agent doublonNom = new Agent();
        doublonNom.setNom(a.getNom());
        doublonNom.setJetonEmpreinte(UUID.randomUUID().toString().replace("-", "") + "aa");
        assertThatThrownBy(() -> agentRepository.saveAndFlush(doublonNom))
                .isInstanceOf(DataIntegrityViolationException.class);

        Agent doublonEmpreinte = new Agent();
        doublonEmpreinte.setNom("autre-" + System.nanoTime());
        doublonEmpreinte.setJetonEmpreinte(a.getJetonEmpreinte());
        assertThatThrownBy(() -> agentRepository.saveAndFlush(doublonEmpreinte))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unJobAgentReferenceSonAgent() {
        Agent a = agent("agent-job");
        Job job = jobAgent(application(), a);

        // Relecture dans une transaction : la relation est paresseuse
        transaction.executeWithoutResult(s -> {
            Job relu = jobRepository.findById(job.getId()).orElseThrow();
            assertThat(relu.getType()).isEqualTo(JobType.AGENT);
            assertThat(relu.getAgent().getNom()).isEqualTo(a.getNom());
            assertThat(relu.getAgentId()).isEqualTo(a.getId());
        });
    }

    @Test
    void unJobSansAgentExposeUnIdentifiantNul() {
        Job job = new Job();
        assertThat(job.getAgent()).isNull();
        assertThat(job.getAgentId()).isNull();
        assertThat(new Run().getAgentId()).isNull();
    }

    @Test
    void jobEtRunExposentAgentIdSansJamaisSerialiserLEntiteAgent() {
        Application app = application();
        Agent a = agent("agent-json");
        Job job = jobAgent(app, a);
        Production p = production(app, ProductionStatus.RUNNING, 12);
        Run r = runFige(p, job, RunStatus.RUNNING, a, Instant.now(), null);

        transaction.executeWithoutResult(s -> {
            JsonNode jobJson = json.valueToTree(jobRepository.findById(job.getId()).orElseThrow());
            assertThat(jobJson.has("agent")).isFalse();
            assertThat(jobJson.get("agentId").asLong()).isEqualTo(a.getId());

            JsonNode runJson = json.valueToTree(runRepository.findById(r.getId()).orElseThrow());
            assertThat(runJson.has("agent")).isFalse();
            assertThat(runJson.get("agentId").asLong()).isEqualTo(a.getId());
            // Aucune trace du jeton, même par la relation du run vers son job
            assertThat(runJson.toString()).doesNotContain("jetonEmpreinte").doesNotContain(a.getJetonEmpreinte());
            assertThat(json.valueToTree(a).has("jetonEmpreinte")).isFalse();
        });
    }

    @Test
    void deuxRunsNePeuventPartagerUnLancementId() {
        Application app = application();
        Production p = production(app, ProductionStatus.RUNNING, 10);
        Job job = jobAgent(app, agent("agent-lancement"));
        String lancementId = UUID.randomUUID().toString();

        Run premier = new Run();
        premier.setProduction(p);
        premier.setJob(job);
        premier.setLancementId(lancementId);
        runRepository.saveAndFlush(premier);

        assertThat(runRepository.findByLancementId(lancementId)).get().extracting(Run::getId).isEqualTo(premier.getId());
        assertThat(runRepository.findByLancementId(UUID.randomUUID().toString())).isEmpty();

        Run second = new Run();
        second.setProduction(p);
        second.setJob(job);
        second.setLancementId(lancementId);
        assertThatThrownBy(() -> runRepository.saveAndFlush(second))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void plusieursRunsSansLancementIdCohabitent() {
        Application app = application();
        Production p = production(app, ProductionStatus.RUNNING, 11);
        Job job = jobAgent(app, agent("agent-sans-lancement"));
        runRepository.saveAndFlush(run(p, job, RunStatus.PENDING, null));
        runRepository.saveAndFlush(run(p, job, RunStatus.PENDING, null));
    }

    @Test
    void pendingsPourAgentIgnoreLesRetriesDifferesEtLesAutresAgents() {
        Application app = application();
        Agent a = agent("agent-a");
        Agent b = agent("agent-b");
        Job jobA = jobAgent(app, a);
        Job jobB = jobAgent(app, b);
        Production enCours = production(app, ProductionStatus.RUNNING, 20);
        Production enAttente = production(app, ProductionStatus.PENDING, 21);
        Instant now = Instant.parse("2031-03-01T10:00:00Z");

        Run sansDelai = run(enCours, jobA, RunStatus.PENDING, null);
        Run retryEchu = run(enCours, jobA, RunStatus.PENDING, now.minusSeconds(5));
        Run retryPile = run(enCours, jobA, RunStatus.PENDING, now);
        run(enCours, jobA, RunStatus.PENDING, now.plusSeconds(5));          // retry différé : exclu
        run(enCours, jobB, RunStatus.PENDING, null);                        // autre agent : exclu
        run(enCours, jobA, RunStatus.RUNNING, null);                        // pas PENDING : exclu
        run(enCours, jobA, RunStatus.WAITING, null);                        // pas PENDING : exclu
        run(enAttente, jobA, RunStatus.PENDING, null);                      // production non RUNNING : exclu

        List<Run> remis = runRepository.pendingsPourAgent(a.getId(), now);

        assertThat(remis).extracting(Run::getId).containsExactly(sansDelai.getId(), retryEchu.getId(), retryPile.getId());
        // Job et production chargés : lisibles hors transaction
        assertThat(remis).allSatisfy(r -> {
            assertThat(r.getJob().getType()).isEqualTo(JobType.AGENT);
            assertThat(r.getJob().getName()).isEqualTo(jobA.getName());
            assertThat(r.getProduction().getStatus()).isEqualTo(ProductionStatus.RUNNING);
        });
        assertThat(runRepository.pendingsPourAgent(b.getId(), now)).hasSize(1);
    }

    @Test
    void compterRunningDeLAgentCompteLesRunsFigesSurLAgent() {
        Application app = application();
        Agent a = agent("agent-compte");
        Agent b = agent("agent-compte-autre");
        Job job = jobAgent(app, a);
        Production p = production(app, ProductionStatus.RUNNING, 30);

        runFige(p, job, RunStatus.RUNNING, a, null, null);
        runFige(p, job, RunStatus.RUNNING, a, null, null);
        runFige(p, job, RunStatus.DONE_OK, a, null, null);                  // terminé : non compté
        runFige(p, job, RunStatus.RUNNING, b, null, null);                  // autre agent : non compté
        run(p, job, RunStatus.RUNNING, null);                               // agent non figé : non compté

        assertThat(runRepository.compterRunningDeLAgent(a.getId())).isEqualTo(2);
        assertThat(runRepository.compterRunningDeLAgent(b.getId())).isEqualTo(1);
    }

    @Test
    void remisSansRecuNeRendQueLesRunsRemisSansAccuseAvantLeSeuil() {
        Application app = application();
        Agent a = agent("agent-remis");
        Job job = jobAgent(app, a);
        Production p = production(app, ProductionStatus.RUNNING, 40);
        Instant avant = Instant.parse("2031-03-01T10:00:00Z");

        Run ancien = runFige(p, job, RunStatus.RUNNING, a, avant.minusSeconds(61), null);
        runFige(p, job, RunStatus.RUNNING, a, avant, null);                            // pile au seuil : exclu
        runFige(p, job, RunStatus.RUNNING, a, avant.minusSeconds(120), avant.minusSeconds(100)); // RECU : exclu
        runFige(p, job, RunStatus.PENDING, a, avant.minusSeconds(120), null);          // pas RUNNING : exclu
        runFige(p, job, RunStatus.RUNNING, null, avant.minusSeconds(120), null);       // pas d'agent : exclu

        assertThat(runRepository.remisSansRecu(a.getId(), avant)).extracting(Run::getId).containsExactly(ancien.getId());
    }

    @Test
    void unRunPorteSonAgentEtSesHorodatagesDeRemise() {
        Application app = application();
        Agent a = agent("agent-run");
        Job job = jobAgent(app, a);
        Production p = production(app, ProductionStatus.RUNNING, 50);
        Instant remis = Instant.parse("2031-03-01T10:00:00Z");
        Instant recu = remis.plusSeconds(1);
        Run r = runFige(p, job, RunStatus.RUNNING, a, remis, recu);

        Run relu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(relu.getAgentId()).isEqualTo(a.getId());
        assertThat(relu.getRemisLe()).isEqualTo(remis);
        assertThat(relu.getRecuLe()).isEqualTo(recu);
    }

    @Test
    void lesOrdresEnAttenteSeRelisentParAgentDansLOrdre() {
        Agent a = agent("agent-ordres");
        Agent b = agent("agent-ordres-autre");
        AgentOrdreEnAttente premier = ordreRepository.save(new AgentOrdreEnAttente(a.getId(), "ARRETER", "lancement-1"));
        ordreRepository.save(new AgentOrdreEnAttente(b.getId(), "ARRETER", "lancement-x"));
        AgentOrdreEnAttente second = ordreRepository.save(new AgentOrdreEnAttente(a.getId(), "ARRETER", "lancement-2"));

        List<AgentOrdreEnAttente> ordres = ordreRepository.findByAgentIdOrderById(a.getId());

        assertThat(ordres).extracting(AgentOrdreEnAttente::getId).containsExactly(premier.getId(), second.getId());
        assertThat(ordres).extracting(AgentOrdreEnAttente::getLancementId).containsExactly("lancement-1", "lancement-2");
        assertThat(ordres.get(0).getType()).isEqualTo("ARRETER");
        assertThat(ordres.get(0).getCreeLe()).isNotNull();
    }

    @Test
    void verrouParIdentifiantRendLAgent() {
        Agent a = agent("agent-verrou");
        transaction.executeWithoutResult(s ->
                assertThat(agentRepository.lockById(a.getId())).get().extracting(Agent::getNom).isEqualTo(a.getNom()));
    }

    private Run runFige(Production p, Job job, RunStatus statut, Agent agent, Instant remisLe, Instant recuLe) {
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(statut);
        r.setAgent(agent);
        r.setRemisLe(remisLe);
        r.setRecuLe(recuLe);
        return runRepository.save(r);
    }
}
