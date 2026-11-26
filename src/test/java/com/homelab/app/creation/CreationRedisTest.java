package com.homelab.app.creation;

import com.homelab.app.JobsDeTest;
import com.homelab.app.domain.*;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.TriggerScheduler;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Création des productions dans le magasin d'exécution (mode redis, magasin en mémoire) : rien n'est écrit dans postgres. */
@AutoConfigureMockMvc
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class CreationRedisTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    /** Créneau de référence (cycle de 30 s aligné sur minuit) : jour lointain, aucune autre classe n'y produit. */
    private static final Instant T = LocalDateTime.of(2047, 3, 12, 12, 0, 30).atZone(PARIS).toInstant();
    /** Date de production : jour du créneau moins 1 (décalage par défaut des déclencheurs). */
    private static final LocalDate JOUR = LocalDateTime.ofInstant(T, PARIS).toLocalDate().minusDays(1);

    static class Horloge extends Clock {
        volatile Instant fige;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return fige != null ? fige : Instant.now(); }
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Horloge horlogeDeTest() {
            return new Horloge();
        }
    }

    @Autowired Horloge horloge;
    @Autowired ClockService clock;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired SchedulerProperties properties;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired SautEtapePrevuRepository sautRepository;
    @Autowired MagasinExecutions magasin;
    @Autowired MeterRegistry registry;
    @Autowired com.homelab.app.scheduler.creation.RegistreProductions registre;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    com.homelab.app.tempsreel.PublicateurTempsReel publicateur;
    @Autowired MockMvc mockMvc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired ProductionVariableRepository variableRepository;

    private Environment app;
    private Job job;
    private final List<Chain> creees = new ArrayList<>();

    @BeforeEach
    void init() {
        triggerRepository.findAll().forEach(t -> {
            t.setEnabled(false);
            triggerRepository.save(t);
        });
        app = new Environment();
        app.setCode("CRR-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        horloge.fige = T.plusSeconds(1);
    }

    @AfterEach
    void fin() {
        for (Chain c : creees) {
            for (Production p : productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())) {
                productionRepository.delete(p);
            }
            triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, c.getId()));
        }
        creees.clear();
        properties.getCreneaux().setAnticipationMs(0);
        horloge.fige = null;
    }

    private Chain chaine() {
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName("chaine-" + N.incrementAndGet());
        c = chainRepository.save(c);
        etape(c);
        creees.add(c);
        return c;
    }

    private ChainStep etape(Chain c) {
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        return stepRepository.save(s);
    }

    private JobTrigger cron(Chain c) {
        JobTrigger t = declencheur(c, ScheduleType.CRON);
        t.setCronExpression("30 0 12 * * *");
        t.setLastFiredAt(T.minusSeconds(3600));
        return triggerRepository.save(t);
    }

    private JobTrigger cyclique(Chain c) {
        JobTrigger t = declencheur(c, ScheduleType.CYCLIC);
        t.setCycleSeconds(30);
        t.setLastFiredAt(T.minusSeconds(15));
        return triggerRepository.save(t);
    }

    private JobTrigger declencheur(Chain c, ScheduleType type) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(type);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        return t;
    }

    private void calculer() {
        triggerScheduler.computeProductions(clock.now());
    }

    private double sautes(Chain c) {
        var compteur = registry.find("scheduler_cycles_sautes_total")
                .tags("environnement", app.getCode(), "chaine", c.getName()).counter();
        return compteur == null ? 0 : compteur.count();
    }

    @Test
    void cronCreeLaProductionDansLeMagasin() {
        Chain c = chaine();
        cron(c);
        calculer();

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())).isEmpty();
        long idProduction = idProduction(c, 0);
        assertThat(idProduction).isGreaterThanOrEqualTo(1_000_000_000_000L);
        EtatProduction p = magasin.production(idProduction).orElseThrow();
        assertThat(p.statut()).isEqualTo(ProductionStatus.PENDING);
        assertThat(p.prevueLe()).isNull();
        assertThat(p.versionChaine()).isEqualTo(c.getVersion().intValue());
        List<EtatRun> runs = magasin.runs(idProduction);
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).id()).isGreaterThanOrEqualTo(1_000_000_000_000L);
        assertThat(runs.get(0).statut()).isEqualTo(RunStatus.WAITING);
        assertThat(runRepository.findByProductionId(idProduction)).isEmpty();
    }

    @Test
    void cronIdempotent() {
        Chain c = chaine();
        JobTrigger t = cron(c);
        calculer();
        long premiere = idProduction(c, 0);
        // même créneau rejoué : la marque du déclencheur est reculée
        t = triggerRepository.findById(t.getId()).orElseThrow();
        t.setLastFiredAt(T.minusSeconds(3600));
        triggerRepository.save(t);
        calculer();

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(idProduction(c, 0)).isEqualTo(premiere);
    }

    @Test
    void cronIdempotentAvecProductionDAvantLaBascule() {
        Chain c = chaine();
        Production ancienne = new Production();
        ancienne.setChain(c);
        ancienne.setDateProduction(JOUR);
        ancienne.setStatus(ProductionStatus.DONE_OK);
        productionRepository.save(ancienne);
        cron(c);
        calculer();

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).isEmpty();
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())).hasSize(1);
    }

    @Test
    void cycliqueSauteSiProductionActiveDansLeMagasin() {
        Chain c = chaine();
        cyclique(c);
        calculer(); // créneau T : occurrence 0
        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(magasin.nombreProductionsActives(c.getId())).isPositive();
        double avant = sautes(c);

        horloge.fige = T.plusSeconds(31); // créneau T + 30 s passé, première occurrence toujours active
        calculer();

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(sautes(c)).isEqualTo(avant + 1);
    }

    @Test
    void cycliqueNouvelleOccurrence() {
        Chain c = chaine();
        cyclique(c);
        calculer();
        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);

        // la clôture (retrait des actives) n'arrive qu'au lot 5 : le test vide l'ensemble à la main
        ((MagasinMemoire) magasin).retirerActives(c.getId());
        horloge.fige = T.plusSeconds(31);
        calculer();

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(1);
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())).isEmpty();
    }

    @Test
    void productionsLieesCreeesEnCascade() {
        Chain a = chaine();
        Chain b = chaine();
        linkRepository.save(new ChainLink(a.getId(), b.getId(), DependencyCondition.ON_SUCCESS));
        try {
            cron(a);
            calculer();

            assertThat(magasin.derniereOccurrence(a.getId(), JOUR)).hasValue(0);
            assertThat(magasin.derniereOccurrence(b.getId(), JOUR)).hasValue(0);
            assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(b.getId())).isEmpty();
        } finally {
            linkRepository.findByFromChainId(a.getId()).forEach(linkRepository::delete);
        }
    }

    @Test
    void sautPrevuCreeUnRunSkipped() {
        Chain c = chaine();
        ChainStep etape = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(c.getId()).get(0);
        sautRepository.save(new SautEtapePrevu(etape.getId(), JOUR, "test"));
        cron(c);
        calculer();

        List<EtatRun> runs = magasin.runs(idProduction(c, 0));
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(runs.get(0).sauteParOperateur()).isTrue();
        assertThat(runs.get(0).fin()).isNotNull();
        assertThat(runs.get(0).details()).contains("sauté par l'opérateur");
    }

    @Test
    void creationAnticipeePosePrevueLe() {
        properties.getCreneaux().setAnticipationMs(10_000);
        Chain c = chaine();
        cron(c);
        horloge.fige = T.minusSeconds(10);
        calculer();

        EtatProduction p = magasin.production(idProduction(c, 0)).orElseThrow();
        assertThat(p.prevueLe()).isEqualTo(T);
    }

    /** Webhook sur une chaîne : renvoie {id du déclencheur, jeton}. */
    private String[] webhook(Chain c) throws Exception {
        String reponse = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/triggers").contentType("application/json")
                        .content("{\"targetId\":" + c.getId() + ",\"scheduleType\":\"WEBHOOK\",\"productionDateOffset\":0,"
                                + "\"webhookMapping\":\"BRANCHE=ref\"}"))
                .andReturn().getResponse().getContentAsString();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(reponse);
        return new String[]{json.get("id").asText(), json.get("webhookJeton").asText()};
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder appel(String[] h) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/hooks/" + h[0])
                .header("X-Forwarded-For", "10.7." + (Long.parseLong(h[0]) / 250) + "." + (Long.parseLong(h[0]) % 250 + 1))
                .header("X-Hook-Token", h[1]).contentType("application/json").content("{\"ref\":\"main\"}");
    }

    @Test
    void creerRetrouveLaProductionExistanteQuandLIdDiffere() {
        properties.getCreneaux().setAnticipationMs(10_000);
        Chain c = chaine();
        Instant maintenant = T.minusSeconds(10);
        // production déjà dans le magasin (id A), un run
        long idA = 1_000_000_000_000L + 777_000L + N.incrementAndGet();
        magasin.creerProduction(new EtatProduction(idA, c.getId(), JOUR, 0, ProductionStatus.PENDING, 0, null),
                List.of(new EtatRun(idA + 1, idA, 1L, 1L, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null,
                        null, false, null)));
        var compteurAvant = registry.find("scheduler_productions_anticipees_total").counter();
        double anticipeesAvant = compteurAvant == null ? 0 : compteurAvant.count();
        org.mockito.Mockito.clearInvocations(publicateur);

        // créneau futur : une création réelle compterait une anticipation et publierait PRODUCTION_UPDATED
        Production rendue = tx.execute(st -> registre.creer(c, JOUR, 0, T, maintenant));

        assertThat(rendue.getId()).isEqualTo(idA);
        assertThat(magasin.runs(idA)).hasSize(1);
        var compteurApres = registry.find("scheduler_productions_anticipees_total").counter();
        assertThat(compteurApres == null ? 0 : compteurApres.count()).isEqualTo(anticipeesAvant);
        org.mockito.Mockito.verify(publicateur, org.mockito.Mockito.never()).publier(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void webhookCreeLaProductionDansLeMagasin() throws Exception {
        Chain c = chaine();
        String[] h = webhook(c);
        String reponse = mockMvc.perform(appel(h).header("Idempotency-Key", "cle-redis"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(reponse).get("productionId").asLong();

        assertThat(id).isGreaterThanOrEqualTo(1_000_000_000_000L);
        assertThat(magasin.production(id)).isPresent();
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())).isEmpty();
        assertThat(variableRepository.entrees(id)).extracting(ProductionVariable::getName).containsExactly("BRANCHE");
    }

    @Test
    void webhookRejouAvecLaMemeCleRenvoieLaMemeProduction() throws Exception {
        Chain c = chaine();
        String[] h = webhook(c);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var statut = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();
        String premier = mockMvc.perform(appel(h).header("Idempotency-Key", "cle-rejeu"))
                .andExpect(statut.isCreated()).andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(appel(h).header("Idempotency-Key", "cle-rejeu"))
                .andExpect(statut.isOk()).andReturn().getResponse().getContentAsString();

        assertThat(mapper.readTree(second).get("rejoue").asBoolean()).isTrue();
        assertThat(mapper.readTree(second).get("productionId").asLong())
                .isEqualTo(mapper.readTree(premier).get("productionId").asLong());
        assertThat(magasin.derniereOccurrence(c.getId(), LocalDate.now(PARIS))).isNotNull();
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())).isEmpty();
    }

    @Test
    void webhookRefuseUneProductionExistanteDansLeMagasin() throws Exception {
        Chain c = chaine();
        String[] h = webhook(c);
        mockMvc.perform(appel(h)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated());
        mockMvc.perform(appel(h)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
    }

    private long idProduction(Chain c, int occurrence) {
        return magasin.idProduction(c.getId(), JOUR, occurrence).orElseThrow();
    }
}
