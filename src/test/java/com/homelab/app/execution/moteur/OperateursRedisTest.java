package com.homelab.app.execution.moteur;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.execution.ArchiveProductions;
import com.homelab.app.execution.BlocsIdentifiants;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.execution.shard.ShardRouter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Actions de l'opérateur en mode redis (magasin en mémoire, exécuteur SIMULE) : routes REST, audit, état du magasin, rien dans
 * la table {@code run}, et le moteur termine la production après une reprise ou un forçage.
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
@AutoConfigureMockMvc
class OperateursRedisTest {

    private static final AtomicLong IDS = new AtomicLong(1_000_000_500_000L);

    @Autowired MoteurRedis moteur;
    @Autowired MagasinExecutions magasin;
    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired RunRepository runs;
    @Autowired AuditLogRepository audits;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired ArchiveProductions archive;
    @Autowired SourceConfiguration source;
    @Autowired AuditService auditService;
    @Autowired ClockService clock;
    @Autowired PublicateurTempsReel temps;
    @Autowired SchedulerMetrics metrics;
    @Autowired java.util.Collection<RunExecutor> executeurs;

    /** Chaîne A -> B (ON_SUCCESS) et une production dans le magasin. */
    private class Jeu {
        final Chain chaine;
        final ChainStep a;
        final ChainStep b;
        long p;
        long ra;
        long rb;

        Jeu(String code, ProductionStatus statut, RunStatus sa, RunStatus sb) {
            Environment env = new Environment();
            env.setCode(code);
            env = environments.save(env);
            Chain c = new Chain();
            c.setEnvironment(env);
            c.setName("chaine-" + code);
            chaine = chaines.save(c);
            a = etape("a");
            b = etape("b");
            ChainDependency dep = new ChainDependency();
            dep.setStep(b);
            dep.setDependsOnStep(a);
            dep.setCondition(DependencyCondition.ON_SUCCESS);
            dependances.save(dep);
            p = IDS.addAndGet(10);
            ra = p + 1;
            rb = p + 2;
            magasin.creerProduction(new EtatProduction(p, chaine.getId(), LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING,
                            chaine.getVersion().intValue(), null),
                    List.of(run(ra, a, sa), run(rb, b, sb)));
            if (statut == ProductionStatus.DONE_KO || statut == ProductionStatus.DONE_OK) {
                assertThat(magasin.cloturer(p, statut, Instant.now())).isTrue();
            }
        }

        private ChainStep etape(String nom) {
            Job job = new Job();
            job.setChainId(chaine.getId());
            job.setName(nom);
            job.setType(JobType.SIMULE);
            job.setTaskPayload("{\"dureeMs\":20}");
            job = jobs.save(job);
            ChainStep e = new ChainStep();
            e.setChain(chaine);
            e.setJob(job);
            e.setName(nom);
            return etapes.save(e);
        }

        private EtatRun run(long id, ChainStep e, RunStatus st) {
            return new EtatRun(id, p, e.getId(), e.getJob().getId(), JobType.SIMULE, st, 0, null,
                    st == RunStatus.WAITING ? null : Instant.now(), null, st == RunStatus.DONE_KO ? 1 : null, null, false, null);
        }

        void jusquA(ProductionStatus voulu) throws Exception {
            long limite = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < limite && magasin.production(p).orElseThrow().statut() != voulu) {
                moteur.cycle();
                Thread.sleep(30);
            }
            assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(voulu);
        }

        List<AuditLog> audit(String action) {
            return audits.findAll().stream().filter(l -> action.equals(l.getAction()) && chaine.getId().equals(l.getChainId()))
                    .toList();
        }
    }

    /** #265 : statut attendu vérifié par le script (409 ETAT_CHANGE, rien n'est modifié), motif obligatoire, motif dans l'audit. */
    @Test
    void gesteAvecStatutAttenduEtMotif() throws Exception {
        Jeu j = new Jeu("OPR-GESTE", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MOTIF_OBLIGATOIRE"));
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json")
                        .content("{\"motif\":\"x\",\"statutAttendu\":\"ABORTED\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
        assertThat(magasin.run(j.p, j.ra).orElseThrow().statut()).isEqualTo(RunStatus.DONE_KO);
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json")
                        .content("{\"statutAttendu\":\"NIMPORTE\",\"motif\":\"x\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json")
                        .content("{\"motif\":\"fichier rejoué à la main\",\"statutAttendu\":\"DONE_KO\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));
        assertThat(j.audit("FORCE_OK_RUN")).singleElement()
                .satisfies(l -> assertThat(l.getMotif()).isEqualTo("fichier rejoué à la main"));
        // reprise : statut attendu sur la production
        mvc.perform(post("/api/v1/productions/{id}/resume", j.p).contentType("application/json")
                        .content("{\"statutAttendu\":\"DONE_KO\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
    }

    /** #265 : lancer sans attendre ; le prérequis en échec est ignoré pour ce run, que le moteur joue. */
    @Test
    void lancerSansAttendre() throws Exception {
        Jeu j = new Jeu("OPR-LANCER", ProductionStatus.PENDING, RunStatus.DONE_KO, RunStatus.WAITING);
        mvc.perform(post("/api/v1/runs/{id}/start-now", j.rb))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MOTIF_OBLIGATOIRE"));
        mvc.perform(post("/api/v1/runs/{id}/start-now", j.ra).contentType("application/json").content("{\"motif\":\"x\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
        mvc.perform(post("/api/v1/runs/{id}/start-now", j.rb).header("X-Operator", "alice").contentType("application/json")
                        .content("{\"motif\":\"amont rejoué ailleurs\",\"statutAttendu\":\"WAITING\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(j.audit("START_RUN_NOW")).singleElement()
                .satisfies(l -> assertThat(l.getMotif()).isEqualTo("amont rejoué ailleurs"));
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite && magasin.run(j.p, j.rb).orElseThrow().statut() != RunStatus.DONE_OK) {
            moteur.cycle();
            Thread.sleep(30);
        }
        assertThat(magasin.run(j.p, j.rb).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
    }

    /** #265 : la file d'incidents lit le magasin ; un incident sort de la file dès que son run est forcé. */
    @Test
    void fileDIncidentsDuMagasin() throws Exception {
        Jeu j = new Jeu("OPR-INC", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incidents.length()").value(1))
                .andExpect(jsonPath("$.incidents[0].runId").value(j.ra))
                .andExpect(jsonPath("$.incidents[0].reference.productionId").value(j.p))
                .andExpect(jsonPath("$.incidents[0].impacts[0].jobs[0]").value("b"));
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json").content("{\"motif\":\"x\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.incidents.length()").value(0));
    }

    /** #266 : prise en charge d'un incident du magasin (run absent de la table run). */
    @Test
    void priseEnChargeDUnRunDuMagasin() throws Exception {
        Jeu j = new Jeu("OPR-PEC", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/v1/exploitation/incidents/{id}/prise-en-charge", j.ra).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.par.login").value("alice"));
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(jsonPath("$.incidents[0].priseEnCharge.par.login").value("alice"));
        assertThat(j.audit("PRISE_EN_CHARGE")).singleElement().satisfies(l -> assertThat(l.getProductionId()).isEqualTo(j.p));
    }

    /** #267 : le plan et l'historique lisent les productions du magasin. */
    @Test
    void planEtHistoriqueDuMagasin() throws Exception {
        Jeu j = new Jeu("OPR-PLAN", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        mvc.perform(get("/api/v1/exploitation/plan").param("date", "2026-11-23")
                        .param("environmentId", j.chaine.getEnvironmentId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voies[0].productionId").value(j.p))
                .andExpect(jsonPath("$.voies[0].statut").value("DONE_KO"));
        mvc.perform(get("/api/v1/exploitation/historique").param("du", "2026-11-23").param("au", "2026-11-23")
                        .param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].ko").value(1))
                .andExpect(jsonPath("$[0].etat").value("KO"));
        mvc.perform(get("/api/v1/exploitation/historique").param("du", "2026-11-23").param("au", "2026-11-23")
                        .param("jobId", j.a.getJob().getId().toString()))
                .andExpect(jsonPath("$[0].ko").value(1));
    }

    /** #265 : relancer un run en mode redis (il n'existait que le chemin postgres) : il repart comme neuf et le moteur le joue. */
    @Test
    void relancerUnRun() throws Exception {
        Jeu j = new Jeu("OPR-RERUN", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        long avant = runs.count();
        mvc.perform(post("/api/v1/runs/{id}/rerun", j.ra).contentType("application/json")
                        .content("{\"statutAttendu\":\"WAITING\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
        mvc.perform(post("/api/v1/runs/{id}/rerun", j.ra).header("X-Operator", "alice").contentType("application/json")
                        .content("{\"motif\":\"réseau revenu\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WAITING"));
        assertThat(j.audit("RERUN_RUN")).singleElement()
                .satisfies(l -> {
                    assertThat(l.getDetails()).contains("run " + j.ra);
                    assertThat(l.getMotif()).isEqualTo("réseau revenu");
                    assertThat(l.getRunId()).isEqualTo(j.ra);
                    assertThat(l.getProductionId()).isEqualTo(j.p);
                });
        j.jusquA(ProductionStatus.DONE_OK);
        assertThat(runs.count()).isEqualTo(avant);
    }

    @Test
    void forcerOkRouvreLaProductionEtLeMoteurLaTermine() throws Exception {
        Jeu j = new Jeu("OPR-FORCE", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);
        long avant = runs.count();

        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));

        assertThat(magasin.estForce(j.p, j.ra)).isTrue();
        assertThat(magasin.run(j.p, j.rb).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(magasin.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(j.audit("FORCE_OK_RUN")).hasSize(1);
        assertThat(j.audit("FORCE_OK_RUN").get(0).getTarget()).isEqualTo("run " + j.ra);
        j.jusquA(ProductionStatus.DONE_OK);
        assertThat(magasin.run(j.p, j.rb).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runs.count()).as("rien dans la table run").isEqualTo(avant);
        // un second forçage est refusé : 409
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.ra).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "alice")).andExpect(status().isConflict());
    }

    @Test
    void reprendreRemetLesEchecsEtLeMoteurLaTermine() throws Exception {
        Jeu j = new Jeu("OPR-REPRISE", ProductionStatus.DONE_KO, RunStatus.DONE_KO, RunStatus.SKIPPED);

        mvc.perform(post("/api/v1/productions/{id}/resume", j.p).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));

        assertThat(j.audit("RESUME_PRODUCTION")).hasSize(1);
        assertThat(j.audit("RESUME_PRODUCTION").get(0).getDetails()).isEqualTo("2 run(s) repris dont 1 en échec");
        j.jusquA(ProductionStatus.DONE_OK);
        assertThat(magasin.run(j.p, j.ra).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void reprendreUneProductionEnCoursEstUnConflit() throws Exception {
        Jeu j = new Jeu("OPR-CONFLIT", ProductionStatus.PENDING, RunStatus.DONE_KO, RunStatus.WAITING);
        mvc.perform(post("/api/v1/productions/{id}/resume", j.p)).andExpect(status().isConflict());
        assertThat(magasin.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.PENDING);
    }

    @Test
    void maintenirLibererSauterEtDefinirUnStatut() throws Exception {
        Jeu j = new Jeu("OPR-RUN", ProductionStatus.PENDING, RunStatus.WAITING, RunStatus.WAITING);

        mvc.perform(post("/api/v1/runs/{id}/hold", j.ra).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("HELD"));
        assertThat(j.audit("HOLD_RUN")).hasSize(1);
        mvc.perform(post("/api/v1/runs/{id}/hold", j.ra)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/runs/{id}/release", j.ra)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WAITING"));
        mvc.perform(post("/api/v1/runs/{id}/release", j.ra)).andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/runs/{id}/skip", j.ra).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SKIPPED"))
                .andExpect(jsonPath("$.skippedByOperator").value(true));
        assertThat(magasin.run(j.p, j.ra).orElseThrow().details()).contains("sauté par l'opérateur alice");
        mvc.perform(post("/api/v1/runs/{id}/skip", j.ra).contentType("application/json").content("{\"motif\":\"test\"}")).andExpect(status().isConflict());

        mvc.perform(post("/api/v1/runs/{id}/statut", j.rb).contentType("application/json").content("{\"statut\":\"DONE_OK\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));
        mvc.perform(post("/api/v1/runs/{id}/statut", j.rb).contentType("application/json").content("{\"statut\":\"HELD\"}"))
                .andExpect(status().isBadRequest());
        assertThat(j.audit("RUN_STATUS_SET")).hasSize(1);
        // le saut opérateur compte comme terminé OK : le moteur termine la production
        j.jusquA(ProductionStatus.DONE_OK);
    }

    @Test
    void arreterUnRunEtUneProduction() throws Exception {
        Jeu j = new Jeu("OPR-ARRET", ProductionStatus.PENDING, RunStatus.WAITING, RunStatus.WAITING);

        mvc.perform(post("/api/v1/runs/{id}/abort", j.ra)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));
        mvc.perform(post("/api/v1/runs/{id}/abort", j.ra)).andExpect(status().isConflict());
        assertThat(j.audit("ABORT_RUN")).hasSize(1);

        mvc.perform(post("/api/v1/productions/{id}/abort", j.p)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));
        assertThat(magasin.run(j.p, j.rb).orElseThrow().statut()).isEqualTo(RunStatus.ABORTED);
        assertThat(magasin.aArchiver()).contains(j.p);
        assertThat(j.audit("ABORT_PRODUCTION")).hasSize(1);
        mvc.perform(post("/api/v1/productions/{id}/abort", j.p)).andExpect(status().isConflict());
    }

    @Test
    void relancerToutCreeLesRunsDesEtapesAjoutees() throws Exception {
        Jeu j = new Jeu("OPR-RELANCE", ProductionStatus.DONE_OK, RunStatus.DONE_OK, RunStatus.DONE_OK);
        ChainStep c = j.etape("c");

        mvc.perform(post("/api/v1/productions/{id}/rerun", j.p)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));

        assertThat(magasin.runs(j.p)).hasSize(3).allSatisfy(r -> assertThat(r.statut()).isEqualTo(RunStatus.WAITING));
        assertThat(magasin.runs(j.p)).anySatisfy(r -> assertThat(r.etapeId()).isEqualTo(c.getId()));
        assertThat(j.audit("RERUN_PRODUCTION")).hasSize(1);
        j.jusquA(ProductionStatus.DONE_OK);
    }

    @Test
    void runEtProductionInconnusDonnent404() throws Exception {
        mvc.perform(post("/api/v1/runs/{id}/hold", 987_654_321L)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/productions/{id}/resume", 987_654_321L)).andExpect(status().isNotFound());
    }

    @Test
    void relancerSurTroisShardsDonneAuNouveauRunLeShardDeSaProduction() throws Exception {
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(transactions);
        ShardRouter router = new ShardRouter(3);
        JdbcTemplate faux = Mockito.mock(JdbcTemplate.class);
        AtomicLong bloc = new AtomicLong(0);
        Mockito.when(faux.queryForObject(Mockito.anyString(), Mockito.eq(Long.class)))
                .thenAnswer(x -> bloc.getAndAdd(BlocsIdentifiants.TAILLE_BLOC));
        OperateursRedis operateurs = new OperateursRedis(magasin, archive, source, chaines, etapes, auditService, clock,
                temps, new BlocsIdentifiants(faux), metrics, executeurs, router);
        java.util.Set<Integer> residus = new java.util.HashSet<>();
        for (int n = 0; n < 6; n++) {
            Jeu j = new Jeu("OPR-SH" + n, ProductionStatus.DONE_OK, RunStatus.DONE_OK, RunStatus.DONE_OK);
            ChainStep c = j.etape("c");
            tx.execute(st -> operateurs.relancer(j.p, "test"));
            EtatRun nouveau = magasin.runs(j.p).stream().filter(r -> r.etapeId() == c.getId()).findFirst().orElseThrow();
            assertThat(nouveau.id() % 3).isEqualTo(router.shardDe(j.p));
            residus.add(router.shardDe(j.p));
        }
        assertThat(residus).as("productions de plusieurs shards").hasSizeGreaterThan(1);
    }
}
