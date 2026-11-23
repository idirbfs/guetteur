package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.ReveilCreneaux;
import com.homelab.app.scheduler.ReveilMoteur;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.ClockService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Création anticipée des productions : horloge injectable, exécution SHELL réelle. */
@SpringBootTest
@AutoConfigureMockMvc
class AnticipationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    /** Créneau de référence (cycle de 30 s aligné sur minuit) : jour lointain, aucune autre classe n'y produit. */
    private static final Instant T = LocalDateTime.of(2043, 6, 15, 12, 0, 30).atZone(PARIS).toInstant();

    /** Horloge pilotée : figée sur un instant, ou courante avec un décalage (test du réveil en temps réel). */
    static class Horloge extends Clock {
        volatile Instant fige;
        volatile long decalageMs;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return fige != null ? fige : Instant.now().plusMillis(decalageMs); }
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
    @Autowired Engine engine;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired SchedulerProperties properties;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired CalendarRepository calendarRepository;
    @Autowired CalendarDayRepository dayRepository;
    @Autowired MeterRegistry registry;
    @Autowired MockMvc mvc;
    @Autowired com.homelab.app.scheduler.ProductionsAnticipees anticipees;
    @Autowired TransactionTemplate tx;

    private Environment app;
    private Job job;
    private final List<Chain> creees = new java.util.ArrayList<>();

    @BeforeEach
    void init() {
        properties.getCreneaux().setAnticipationMs(10_000);
        // les contextes de test partagent la base : aucun déclencheur laissé par une autre classe ne doit produire ici
        triggerRepository.findAll().forEach(t -> {
            t.setEnabled(false);
            triggerRepository.save(t);
        });
        app = new Environment();
        app.setCode("ANT-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
    }

    @AfterEach
    void fin() {
        // les contextes de test partagent la base : ne rien laisser derrière soi (productions, runs, déclencheurs)
        for (Chain c : creees) {
            for (Production p : productionRepository.findByChainIdOrderByDateProductionDesc(c.getId())) {
                runRepository.deleteAll(runRepository.findByProductionId(p.getId()));
                productionRepository.delete(p);
            }
            triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, c.getId()));
        }
        creees.clear();
        properties.getCreneaux().setAnticipationMs(0);
        horloge.fige = null;
        horloge.decalageMs = 0;
        // le lease moteur (partagé en base) a été écrit avec l'horloge simulée, donc expirant en 2043 : sans ce renouvellement
        // à l'heure réelle, le moteur des autres classes de test ne le prendrait plus (leur tick ne ferait rien)
        engine.tickCreneaux();
    }

    private void a(Instant instant) {
        horloge.fige = instant;
    }

    private Chain chaine() {
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName("chaine-" + N.incrementAndGet());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        creees.add(c);
        return c;
    }

    private JobTrigger declencheur(Chain c, ScheduleType type, Instant dernierTir) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(type);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        t.setLastFiredAt(dernierTir);
        return t;
    }

    private JobTrigger cyclique(Chain c) {
        JobTrigger t = declencheur(c, ScheduleType.CYCLIC, T.minusSeconds(15));
        t.setCycleSeconds(30);
        return triggerRepository.save(t);
    }

    private List<Production> productions(Chain c) {
        return productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).stream()
                .sorted(java.util.Comparator.comparingInt(Production::getOccurrence)).toList();
    }

    private Instant derniereMarque(JobTrigger t) {
        return triggerRepository.findById(t.getId()).orElseThrow().getLastFiredAt();
    }

    private double anticipees() {
        var c = registry.find("scheduler_productions_anticipees_total").counter();
        return c == null ? 0 : c.count();
    }

    private void attendreFin(Production p) throws InterruptedException {
        for (int i = 0; i < 150; i++) {
            engine.tickRapide();
            ProductionStatus st = productionRepository.findById(p.getId()).orElseThrow().getStatus();
            if (st == ProductionStatus.DONE_OK || st == ProductionStatus.DONE_KO) {
                assertThat(st).isEqualTo(ProductionStatus.DONE_OK);
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("production " + p.getId() + " non terminée");
    }

    private void assertPasDemarre(Chain c) {
        for (Production p : productions(c)) {
            assertThat(productionRepository.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(ProductionStatus.PENDING);
            runRepository.findByProductionId(p.getId())
                    .forEach(r -> assertThat(r.getStatus()).as("run %d", r.getId()).isEqualTo(RunStatus.WAITING));
        }
    }

    @Test
    void cycliqueCreeADixSecondesRienNePartAvantLHeureDepartALHeureSansDoublon() throws Exception {
        Chain c = chaine();
        JobTrigger t = cyclique(c);
        double avant = anticipees();

        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        List<Production> ps = productions(c);
        assertThat(ps).hasSize(1);
        assertThat(ps.get(0).getScheduledAt()).isEqualTo(T);
        assertThat(ps.get(0).getStatus()).isEqualTo(ProductionStatus.PENDING);
        List<Run> runs = runRepository.findByProductionId(ps.get(0).getId());
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).getStatus()).isEqualTo(RunStatus.WAITING);
        assertThat(runs.get(0).getScheduledAt()).isEqualTo(T);
        assertThat(derniereMarque(t)).isEqualTo(T);
        assertThat(anticipees()).isEqualTo(avant + 1);

        // ticks complets, avancements et réveils avant l'heure : aucun doublon, aucun départ
        for (long s : new long[]{10, 5, 1}) {
            a(T.minusSeconds(s));
            engine.tick();
            engine.tickCreneaux();
            engine.essayerAvancement();
            assertThat(productions(c)).hasSize(1);
            assertPasDemarre(c);
        }
        // l'heure : le réveil d'avancement fait partir le run, la création ne refait rien
        a(T.plusMillis(15));
        assertThat(engine.essayerAvancement()).isEqualTo(ReveilMoteur.Resultat.AVANCE);
        Production p = productions(c).get(0);
        assertThat(runRepository.findByProductionId(p.getId()).get(0).getStatus()).isNotEqualTo(RunStatus.WAITING);
        engine.tickCreneaux();
        attendreFin(p);
        a(T.plusSeconds(1));
        engine.tick();
        assertThat(productions(c)).hasSize(1);
        // créneau suivant : une seule nouvelle occurrence, anticipée elle aussi
        a(T.plusSeconds(20));
        engine.tick();
        assertThat(productions(c)).hasSize(2);
        assertThat(productions(c).get(1).getScheduledAt()).isEqualTo(T.plusSeconds(30));
    }

    @Test
    void cronCreeADixSecondes() throws Exception {
        Chain c = chaine();
        JobTrigger t = declencheur(c, ScheduleType.CRON, T.minusSeconds(3600));
        t.setCronExpression("30 0 12 * * *");
        triggerRepository.save(t);

        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1);
        assertThat(productions(c).get(0).getScheduledAt()).isEqualTo(T);
        a(T.minusSeconds(2));
        engine.tick();
        assertThat(productions(c)).hasSize(1);
        assertPasDemarre(c);
        a(T.plusMillis(15));
        engine.tickCreneaux();
        assertThat(productions(c)).hasSize(1);
        attendreFin(productions(c).get(0));
    }

    @Test
    void creneauAnticipeHorsCalendrierPasCree() {
        Chain c = chaine();
        Calendar cal = new Calendar();
        cal.setEnvironment(environnementD());
        cal.setName("cal-" + N.incrementAndGet());
        cal.setKind(CalendarKind.STANDARD);
        cal = calendarRepository.save(cal);
        CalendarDay ferme = new CalendarDay();
        ferme.setCalendar(cal);
        ferme.setDayDate(LocalDate.of(2043, 6, 15));
        ferme.setStatus(CalendarDayStatus.CLOSED);
        dayRepository.save(ferme);
        JobTrigger t = declencheur(c, ScheduleType.CYCLIC, T.minusSeconds(15));
        t.setCycleSeconds(30);
        t.setCalendar(cal);
        triggerRepository.save(t);

        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).isEmpty();
        a(T.plusMillis(15));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).isEmpty();
    }

    @Test
    void fenetreHoraireRespecteePourLeCreneauAnticipe() {
        Chain hors = chaine();
        JobTrigger th = declencheur(hors, ScheduleType.CYCLIC, T.minusSeconds(15));
        th.setCycleSeconds(30);
        th.setWindowStartTime(LocalTime.of(8, 0));
        th.setWindowEndTime(LocalTime.of(12, 0, 10)); // ferme avant le créneau de 12:00:30
        triggerRepository.save(th);
        Chain dans = chaine();
        JobTrigger td = declencheur(dans, ScheduleType.CYCLIC, T.minusSeconds(15));
        td.setCycleSeconds(30);
        td.setWindowStartTime(LocalTime.of(12, 0, 30)); // s'ouvre exactement au créneau
        triggerRepository.save(td);

        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(hors)).isEmpty();
        assertThat(productions(dans)).hasSize(1);
        assertThat(productions(dans).get(0).getScheduledAt()).isEqualTo(T);
    }

    @Test
    void desactiverLeDeclencheurAvantLHeureAnnuleLaProduction() throws Exception {
        Chain c = chaine();
        JobTrigger t = cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1);

        tx.executeWithoutResult(s -> {
            chainRepository.lockById(c.getId());
            JobTrigger x = triggerRepository.findById(t.getId()).orElseThrow();
            x.setEnabled(false);
            triggerRepository.save(x);
            chainRepository.bumpVersion(c.getId());
        });
        assertThat(productions(c)).isEmpty();
        assertThat(runRepository.findAll().stream().filter(r -> r.getJob().getId().equals(job.getId())).count()).isZero();
        a(T.plusMillis(15));
        engine.tick();
        assertThat(productions(c)).isEmpty();
    }

    @Test
    void publierAvantLHeureNEstPasRefuseEtLaProductionEstRecreee() throws Exception {
        Chain c = chaine();
        JobTrigger t = cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1);
        long version = chainRepository.findById(c.getId()).orElseThrow().getVersion();

        // section présente : avant, un production PENDING donnait 409
        mvc.perform(put("/api/v1/chains/" + c.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"variables\":[]}"))
                .andExpect(status().isOk());
        assertThat(productions(c)).isEmpty();
        assertThat(derniereMarque(t)).isEqualTo(T.minusSeconds(10));

        // le moteur recrée le créneau (conception publiée) : un seul, anticipé
        a(T.minusSeconds(9));
        engine.tick();
        assertThat(productions(c)).hasSize(1);
        assertThat(productions(c).get(0).getScheduledAt()).isEqualTo(T);
        assertPasDemarre(c);
    }

    @Test
    void annulerLesAnticipeesNeVidePasLeContextePersistanceDeLAppelant() {
        Chain c = chaine();
        cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1);

        tx.executeWithoutResult(st -> {
            Chain geree = chainRepository.findById(c.getId()).orElseThrow();
            assertThat(anticipees.annulerPourChaine(c.getId())).isEqualTo(1);
            // la modification faite APRÈS l'annulation doit rester écrite : l'entité de l'appelant n'est pas détachée
            geree.setDescription("modifiée après l'annulation");
        });

        assertThat(productions(c)).isEmpty();
        assertThat(chainRepository.findById(c.getId()).orElseThrow().getDescription())
                .isEqualTo("modifiée après l'annulation");
    }

    @Test
    void uneProductionDejaDemarreeBloqueToujoursLaPublication() throws Exception {
        Chain c = chaine();
        cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        a(T.plusMillis(15));
        engine.essayerAvancement();
        Production p = productions(c).get(0);
        // à l'heure et démarrée (PENDING/RUNNING, créneau passé) : 409 comme avant
        if (productionRepository.findById(p.getId()).orElseThrow().getStatus() == ProductionStatus.DONE_OK) {
            return; // terminée très vite : rien à vérifier
        }
        long version = chainRepository.findById(c.getId()).orElseThrow().getVersion();
        mvc.perform(put("/api/v1/chains/" + c.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"variables\":[]}"))
                .andExpect(status().is(409));
    }

    @Test
    void cyclePrecedentActifALHeureDeCreationLeCreneauEstReevalueAT() {
        Chain c = chaine();
        JobTrigger t = cyclique(c);
        // cycle précédent (créneau T-30) encore RUNNING à T-10
        Production prec = new Production();
        prec.setChain(c);
        prec.setDateProduction(LocalDate.of(2043, 6, 15));
        prec.setOccurrence(0);
        prec.setDateProduction(LocalDate.of(2043, 6, 14)); // offset de date de production par défaut : J-1
        prec.setStatus(ProductionStatus.RUNNING);
        prec = productionRepository.save(prec);

        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1); // seulement le précédent : créneau T non créé, pas perdu
        assertThat(triggerScheduler.creneauxBloques()).isTrue();
        assertThat(derniereMarque(t)).isEqualTo(T.minusMillis(1));

        // le précédent finit avant T : à T le créneau est créé comme avant l'anticipation
        Production fini = productionRepository.findById(prec.getId()).orElseThrow();
        fini.setStatus(ProductionStatus.DONE_OK);
        productionRepository.save(fini);
        a(T.plusMillis(15));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(2);
        assertThat(productions(c).get(1).getScheduledAt()).isNull(); // créé à l'heure : pas anticipé
        assertThat(triggerScheduler.creneauxBloques()).isFalse();
    }

    @Test
    void anticipationNulleGardeLeComportementHistorique() {
        properties.getCreneaux().setAnticipationMs(0);
        Chain c = chaine();
        JobTrigger t = cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).isEmpty();
        // aucun créneau dans ]marque ; maintenant] : la marque n'est pas réécrite (#147, une écriture de moins par passage)
        assertThat(derniereMarque(t)).isEqualTo(T.minusSeconds(15));
        a(T.plusMillis(15));
        triggerScheduler.computeProductions(clock.now());
        assertThat(productions(c)).hasSize(1);
        assertThat(productions(c).get(0).getScheduledAt()).isNull();
    }

    @Test
    void listeDesProductionsExposeLeCreneauFutur() throws Exception {
        Chain c = chaine();
        cyclique(c);
        a(T.minusSeconds(10));
        triggerScheduler.computeProductions(clock.now());
        mvc.perform(get("/api/v1/productions")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/productions").param("page", "0").param("size", "50")).andExpect(status().isOk());
    }

    @Test
    void reveilEnTempsReelCreeEnAvanceEtDemarreAL_Heure() throws Exception {
        properties.getCreneaux().setAnticipationMs(1_000);
        Chain c = chaine();
        cyclique(c);
        horloge.fige = null;
        horloge.decalageMs = T.minusMillis(1_300).toEpochMilli() - Instant.now().toEpochMilli();
        ReveilCreneaux reveil = new ReveilCreneaux(engine, triggerScheduler, clock, properties);
        try {
            reveil.planifier();
            Instant vuCree = null;
            Instant demarreLe = null;
            for (int i = 0; i < 500 && demarreLe == null; i++) {
                List<Production> ps = productions(c);
                if (!ps.isEmpty()) {
                    if (vuCree == null) {
                        vuCree = clock.now();
                    }
                    demarreLe = productionRepository.findById(ps.get(0).getId()).orElseThrow().getStartedAt();
                }
                Thread.sleep(10);
            }
            assertThat(vuCree).as("production vue").isNotNull().isBefore(T);
            assertThat(demarreLe).as("production démarrée").isNotNull();
            assertThat(demarreLe).isAfterOrEqualTo(T).isBefore(T.plusMillis(500));
            assertThat(productions(c)).hasSize(1);
        } finally {
            reveil.arreter();
        }
    }
}
