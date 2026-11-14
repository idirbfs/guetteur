package com.homelab.app;

import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Sérialisation sur la ligne de la chaîne : une création ou une relance de production attend la fin d'une
 * publication en cours (verrou de ligne pris par le CAS de version), puis voit les étapes publiées.
 * Sans ce verrou, la production serait construite sur les anciennes étapes puis jouée avec les nouveaux liens.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ChainDesignLockTest.Scenario.class)
class ChainDesignLockTest {

    @Autowired Scenario scenario;

    @Test
    void creationDeProductionAttendLaPublicationEtVoitLesNouvellesEtapes() throws Exception {
        scenario.creationAttendLaPublication("DL-CREATION");
    }

    @Test
    void relanceDeProductionAttendLaPublicationEtVoitLesNouvellesEtapes() throws Exception {
        scenario.relanceAttendLaPublication("DL-RELANCE");
    }

    @Test
    void lesEcransHeritesPrennentLeVerrouDeLaChaineEnPremier() throws Exception {
        scenario.ecransHeritesVerrouillentLaChaineEnPremier("DL-ECRANS");
    }

    @Test
    void suppressionDUnDeclencheurDeplaceConcurremmentEstRefusee() throws Exception {
        scenario.suppressionDeclencheurDeplaceRefusee("DL-DEPLACE");
    }

    @Test
    void laPublicationVerrouilleLesJobsModifiesParIdCroissant() throws Exception {
        scenario.jobsModifiesVerrouillesParIdCroissant("DL-ORDRE-JOBS");
    }

    /** Scénarios partagés avec {@link ChainDesignPostgresTest} (bean importé par chaque classe de test). */
    static class Scenario {

        /** Durée pendant laquelle la publication garde le verrou après avoir écrit. */
        private static final long TENUE_MS = 600;

        @Autowired ApplicationRepository applicationRepository;
        @Autowired ChainRepository chainRepository;
        @Autowired JobRepository jobRepository;
        @Autowired ChainStepRepository stepRepository;
        @Autowired JobTriggerRepository triggerRepository;
        @Autowired ProductionRepository productionRepository;
        @Autowired RunRepository runRepository;
        @Autowired ChainDesignService designService;
        @Autowired TriggerScheduler triggerScheduler;
        @Autowired OperatorService operatorService;
        @Autowired TransactionTemplate transactions;
        @Autowired ChainDependencyRepository dependencyRepository;
        @Autowired VariableRepository variableRepository;
        @Autowired AlertRuleRepository alertRuleRepository;
        @Autowired MockMvc mvc;
        @PersistenceContext EntityManager em;

        /**
         * Les écrans CRUD (étapes, liens, suppression de chaîne) doivent verrouiller la chaîne AVANT de
         * toucher une étape ou un lien, comme la publication, le tick et les actions opérateur ; sinon
         * deux ordres de verrous inverses coexistent (interblocage). Pendant qu'une autre transaction tient
         * la chaîne, l'appel de l'écran attend ; une troisième transaction doit alors pouvoir verrouiller
         * la ligne d'étape ou de lien visée : preuve que l'écran ne l'a pas prise avant la chaîne.
         */
        void ecransHeritesVerrouillentLaChaineEnPremier(String code) throws Exception {
            String url = "/api/v1/chains/";

            Chain c1 = chaineAvecUneEtape(code + "-PUT", "A");
            ChainStep a1 = etapes(c1).get(0);
            ecranAttendLaChaine("PUT étape", c1, "chain_step", a1.getId(),
                    put(url + c1.getId() + "/steps/" + a1.getId()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"A2\",\"jobId\":" + a1.getJob().getId() + "}"));
            assertThat(stepRepository.findById(a1.getId()).orElseThrow().getName()).isEqualTo("A2");

            Chain c2 = chaineAvecUneEtape(code + "-DELS", "A");
            ChainStep b2 = ajouterEtape(c2, "B");
            lier(b2, etapes(c2).get(0));
            ecranAttendLaChaine("DELETE étape", c2, "chain_step", b2.getId(),
                    delete(url + c2.getId() + "/steps/" + b2.getId()));
            assertThat(stepRepository.findById(b2.getId())).isEmpty();

            Chain c3 = chaineAvecUneEtape(code + "-POSTD", "A");
            ChainStep a3 = etapes(c3).get(0);
            ChainStep b3 = ajouterEtape(c3, "B");
            ecranAttendLaChaine("POST lien", c3, "chain_step", a3.getId(),
                    post(url + c3.getId() + "/dependencies").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"stepId\":" + b3.getId() + ",\"dependsOnStepId\":" + a3.getId() + "}"));
            assertThat(dependencyRepository.findByStepChainId(c3.getId())).hasSize(1);

            Chain c4 = chaineAvecUneEtape(code + "-DELD", "A");
            ChainDependency d4 = lier(ajouterEtape(c4, "B"), etapes(c4).get(0));
            ecranAttendLaChaine("DELETE lien", c4, "chain_dependency", d4.getId(),
                    delete(url + c4.getId() + "/dependencies/" + d4.getId()));
            assertThat(dependencyRepository.findById(d4.getId())).isEmpty();

            Chain c5 = chaineAvecUneEtape(code + "-POSTS", "A");
            ecranAttendLaChaine("POST étape", c5, null, null,
                    post(url + c5.getId() + "/steps").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"B\",\"jobId\":" + etapes(c5).get(0).getJob().getId() + "}"));
            assertThat(etapes(c5)).hasSize(2);

            Chain c6 = chaineAvecUneEtape(code + "-DELC", "A");
            ChainStep a6 = etapes(c6).get(0);
            ecranAttendLaChaine("DELETE chaîne", c6, "chain_step", a6.getId(), delete(url + c6.getId()));
            assertThat(chainRepository.findById(c6.getId())).isEmpty();

            // sections de la conception : déclencheur de chaîne, variable de chaîne, règle d'alerte
            Chain c7 = chaineAvecUneEtape(code + "-TRG", "A");
            JobTrigger t7 = declencheur(c7);
            ecranAttendLaChaine("PUT déclencheur", c7, "job_trigger", t7.getId(),
                    put("/api/v1/triggers/" + t7.getId()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetId\":" + c7.getId() + ",\"scheduleType\":\"CYCLIC\",\"cycleSeconds\":60}"));
            ecranAttendLaChaine("DELETE déclencheur", c7, "job_trigger", t7.getId(),
                    delete("/api/v1/triggers/" + t7.getId()));
            // la création ne doit verrouiller aucun déclencheur existant de la chaîne avant la chaîne
            JobTrigger t7b = declencheur(c7);
            ecranAttendLaChaine("POST déclencheur", c7, "job_trigger", t7b.getId(),
                    post("/api/v1/triggers").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetId\":" + c7.getId() + ",\"scheduleType\":\"MANUAL\"}"));

            Chain c8 = chaineAvecUneEtape(code + "-VAR", "A");
            Variable v8 = new Variable();
            v8.setScope(VariableScope.CHAIN);
            v8.setScopeId(c8.getId());
            v8.setName("V");
            v8.setValue("1");
            Variable v8s = variableRepository.save(v8);
            ecranAttendLaChaine("PUT variable", c8, "variable", v8s.getId(),
                    put("/api/v1/variables/" + v8s.getId()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scope\":\"CHAIN\",\"scopeId\":" + c8.getId()
                                    + ",\"name\":\"V\",\"value\":\"2\"}"));
            ecranAttendLaChaine("DELETE variable", c8, "variable", v8s.getId(),
                    delete("/api/v1/variables/" + v8s.getId()));
            ecranAttendLaChaine("PUT alerte (création)", c8, null, null,
                    put(url + c8.getId() + "/alert-rule").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"onFailure\":true}"));

            // règle existante : sa ligne (clé chain_id) ne doit pas être verrouillée avant la chaîne
            Chain c9 = chaineAvecUneEtape(code + "-ALR", "A");
            AlertRule r9 = new AlertRule();
            r9.setChainId(c9.getId());
            alertRuleRepository.save(r9);
            ecranAttendLaChaine("PUT alerte (modification)", c9, "alert_rule", "chain_id", c9.getId(),
                    put(url + c9.getId() + "/alert-rule").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"onFailure\":true}"));
            assertThat(alertRuleRepository.findById(c9.getId()).orElseThrow().isOnFailure()).isTrue();
        }

        /**
         * Un déclencheur déplacé de la chaîne A vers la chaîne B entre la lecture de sa cible et sa relecture
         * sous le verrou de A : la suppression ne doit pas toucher B (dont elle ne tient pas le verrou, risque
         * d'interblocage) mais répondre 409. Une transaction tient A ; la suppression lit la cible A puis attend ;
         * la transaction déplace le déclencheur vers B et valide ; la suppression relit B : 409, rien supprimé.
         * Le déplacement n'est libéré qu'une fois la suppression réellement bloquée sur le verrou tenu (vu par la
         * base, {@link #attendreUneSessionBloqueePar}) : une simple attente de durée fixe laisserait, sur une
         * machine lente, la suppression lire la cible après le déplacement (B), donc répondre 200.
         */
        void suppressionDeclencheurDeplaceRefusee(String code) throws Exception {
            Chain a = chaineAvecUneEtape(code + "-A", "A");
            Chain b = chaineAvecUneEtape(code + "-B", "B");
            JobTrigger t = declencheur(a);
            long versionB = chainRepository.findById(b.getId()).orElseThrow().getVersion();

            CountDownLatch tenu = new CountDownLatch(1);
            CountDownLatch deplacer = new CountDownLatch(1);
            AtomicReference<Object> session = new AtomicReference<>();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> verrou = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                    chainRepository.lockById(a.getId());
                    session.set(sessionCourante());
                    tenu.countDown();
                    try {
                        deplacer.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    em.createNativeQuery("UPDATE job_trigger SET target_id = :b WHERE id = :id")
                            .setParameter("b", b.getId()).setParameter("id", t.getId()).executeUpdate();
                }));
                assertThat(tenu.await(5, TimeUnit.SECONDS)).isTrue();

                Future<Integer> suppression = pool.submit(() -> mvc.perform(
                        delete("/api/v1/triggers/" + t.getId())).andReturn().getResponse().getStatus());
                // la transaction ne tient que la ligne de A : une session bloquée par elle attend ce verrou-là,
                // donc la suppression a déjà lu la cible A
                attendreUneSessionBloqueePar(session.get(), suppression,
                        "la suppression doit attendre le verrou de la chaîne A");

                deplacer.countDown();
                verrou.get(5, TimeUnit.SECONDS);
                assertThat(suppression.get(10, TimeUnit.SECONDS)).isEqualTo(409);
            } finally {
                deplacer.countDown();
                pool.shutdownNow();
            }
            assertThat(triggerRepository.findById(t.getId()).orElseThrow().getTargetId()).isEqualTo(b.getId());
            assertThat(chainRepository.findById(b.getId()).orElseThrow().getVersion()).isEqualTo(versionB);
        }

        /** Identifiant de la session de base de la transaction courante (PostgreSQL : pid ; H2 : SESSION_ID()). */
        private Object sessionCourante() {
            String requete = estPostgres() ? "SELECT pg_backend_pid()" : "SELECT SESSION_ID()";
            return em.createNativeQuery(requete).getSingleResult();
        }

        /**
         * Attend (sondage borné à 10 s) qu'une autre session soit bloquée sur un verrou tenu par la session
         * {@code bloqueuse}, vu par la base elle-même : PostgreSQL {@code pg_stat_activity} (attente de type
         * {@code Lock}) et {@code pg_blocking_pids} ; H2 {@code INFORMATION_SCHEMA.SESSIONS.BLOCKER_ID}.
         * Échoue explicitement si l'appel {@code appel} se termine avant ou si personne n'est bloqué à temps.
         */
        private void attendreUneSessionBloqueePar(Object bloqueuse, Future<?> appel, String raison)
                throws InterruptedException {
            String requete = estPostgres()
                    ? "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"
                            + " AND CAST(:s AS integer) = ANY(pg_blocking_pids(pid))"
                    : "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = :s";
            long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < limite) {
                if (appel.isDone()) {
                    fail(raison + " : l'appel s'est terminé sans attendre");
                }
                Number bloquees = transactions.execute(tx -> (Number) em.createNativeQuery(requete)
                        .setParameter("s", bloqueuse).getSingleResult());
                if (bloquees.longValue() > 0) {
                    return;
                }
                Thread.sleep(20);
            }
            fail(raison + " : aucune session bloquée sur le verrou au bout de 10 s");
        }

        private boolean estPostgres() {
            return transactions.execute(tx -> em.unwrap(org.hibernate.Session.class)
                    .doReturningWork(c -> c.getMetaData().getDatabaseProductName())).startsWith("PostgreSQL");
        }

        /**
         * Tient le verrou de la chaîne dans une transaction (au plus ~1 s, sous le délai de verrou de H2),
         * lance l'appel de l'écran, vérifie qu'il attend sans avoir verrouillé la ligne {@code table/id}
         * (nul = pas de ligne à sonder), libère puis vérifie que l'appel aboutit. La sonde est un
         * {@code SELECT ... FOR UPDATE} natif sur la seule table : un verrou JPA sur l'entité joindrait la
         * chaîne (association chargée d'office) et verrouillerait aussi sa ligne.
         */
        private void ecranAttendLaChaine(String nom, Chain chain, String table, Long id,
                                         MockHttpServletRequestBuilder requete) throws Exception {
            ecranAttendLaChaine(nom, chain, table, "id", id, requete);
        }

        /** Idem, la ligne sondée étant désignée par la colonne {@code colonne} (clé de la table). */
        private void ecranAttendLaChaine(String nom, Chain chain, String table, String colonne, Long id,
                                         MockHttpServletRequestBuilder requete) throws Exception {
            CountDownLatch tenu = new CountDownLatch(1);
            CountDownLatch liberer = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                Future<?> verrou = pool.submit(() -> transactions.executeWithoutResult(t -> {
                    chainRepository.lockById(chain.getId());
                    tenu.countDown();
                    try {
                        liberer.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(tenu.await(5, TimeUnit.SECONDS)).isTrue();

                Future<Integer> appel = pool.submit(() -> mvc.perform(requete).andReturn().getResponse().getStatus());
                assertThatThrownBy(() -> appel.get(250, TimeUnit.MILLISECONDS))
                        .as("%s doit attendre le verrou de la chaîne", nom)
                        .isInstanceOf(TimeoutException.class);

                if (table != null) {
                    Future<?> sonde = pool.submit(() -> transactions.executeWithoutResult(
                            t -> em.createNativeQuery("SELECT " + colonne + " FROM " + table + " WHERE " + colonne
                                    + " = :id FOR UPDATE")
                                    .setParameter("id", id).getResultList()));
                    try {
                        sonde.get(700, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException e) {
                        fail(nom + " : la ligne " + table + " " + id
                                + " est verrouillée avant la chaîne (ordre de verrous inversé)");
                    }
                    assertThat(appel.isDone()).as("%s attend toujours la chaîne", nom).isFalse();
                }

                liberer.countDown();
                verrou.get(5, TimeUnit.SECONDS);
                assertThat(appel.get(10, TimeUnit.SECONDS)).as(nom).isBetween(200, 299);
            } finally {
                liberer.countDown();
                pool.shutdownNow();
            }
        }

        /**
         * Une publication qui modifie deux jobs doit verrouiller leurs lignes par id croissant, quel que soit
         * l'ordre des étapes du corps : deux publications qui modifient les deux mêmes jobs dans des ordres
         * opposés ne peuvent alors pas s'interbloquer. Le job d'id le plus petit est tenu par une autre
         * transaction ; la publication (corps : job d'id le plus grand d'abord) doit l'attendre SANS avoir
         * pris le verrou du second : une sonde doit pouvoir verrouiller celui-ci.
         */
        void jobsModifiesVerrouillesParIdCroissant(String code) throws Exception {
            Chain chain = chaineAvecUneEtape(code, "E1");
            Job petit = etapes(chain).get(0).getJob();
            Job grand = new Job();
            grand.setApplication(chain.getApplication());
            grand.setName("j2");
            grand.setType(JobType.SHELL);
            grand.setTaskPayload("echo ok");
            Job grandSauve = jobRepository.save(grand);
            ChainStep e1 = etapes(chain).get(0);
            e1.setOrderHint(2);
            e1 = stepRepository.save(e1);
            // E2 (job d'id le plus grand) vient en premier partout : chargement, corps, écritures
            ChainStep e2 = new ChainStep();
            e2.setChain(chain);
            e2.setJob(grandSauve);
            e2.setName("E2");
            e2.setOrderHint(1);
            e2 = stepRepository.save(e2);
            assertThat(petit.getId()).isLessThan(grandSauve.getId());
            DesignRequest req = new DesignRequest(0L, null, List.of(
                    new StepDesign("s2", e2.getId(), "E2", new JobDesign(grandSauve.getId(),
                            champs(chain, "j2", "echo grand"), null, null)),
                    new StepDesign("s1", e1.getId(), "E1", new JobDesign(petit.getId(),
                            champs(chain, "j", "echo petit"), null, null))),
                    List.of());

            CountDownLatch tenu = new CountDownLatch(1);
            CountDownLatch liberer = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                Future<?> verrou = pool.submit(() -> transactions.executeWithoutResult(t -> {
                    jobRepository.lockById(petit.getId());
                    tenu.countDown();
                    try {
                        liberer.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(tenu.await(5, TimeUnit.SECONDS)).isTrue();

                Future<?> publication = pool.submit(() -> transactions.executeWithoutResult(
                        t -> designService.publish(chain.getId(), req, "test")));
                assertThatThrownBy(() -> publication.get(250, TimeUnit.MILLISECONDS))
                        .as("la publication doit attendre le verrou du job d'id le plus petit")
                        .isInstanceOf(TimeoutException.class);

                Future<?> sonde = pool.submit(() -> transactions.executeWithoutResult(
                        t -> em.createNativeQuery("SELECT id FROM job WHERE id = :id FOR UPDATE")
                                .setParameter("id", grandSauve.getId()).getResultList()));
                try {
                    sonde.get(700, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    fail("le job " + grandSauve.getId() + " est verrouillé avant le job " + petit.getId()
                            + " (verrous des jobs pris dans l'ordre des étapes et non par id croissant)");
                }
                assertThat(publication.isDone()).as("la publication attend toujours").isFalse();

                liberer.countDown();
                verrou.get(5, TimeUnit.SECONDS);
                publication.get(10, TimeUnit.SECONDS);
            } finally {
                liberer.countDown();
                pool.shutdownNow();
            }
            assertThat(jobRepository.findById(petit.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo petit");
            assertThat(jobRepository.findById(grandSauve.getId()).orElseThrow().getTaskPayload())
                    .isEqualTo("echo grand");
        }

        private static com.homelab.app.web.JobController.JobRequest champs(Chain chain, String nom, String payload) {
            return new com.homelab.app.web.JobController.JobRequest(chain.getApplication().getId(), nom, null,
                    JobType.SHELL, payload, null, null, null, null, null);
        }

        private List<ChainStep> etapes(Chain chain) {
            return stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId());
        }

        private ChainStep ajouterEtape(Chain chain, String nom) {
            ChainStep step = new ChainStep();
            step.setChain(chain);
            step.setJob(etapes(chain).get(0).getJob());
            step.setName(nom);
            return stepRepository.save(step);
        }

        /** {@code step} dépend de {@code prerequis}. */
        private ChainDependency lier(ChainStep step, ChainStep prerequis) {
            ChainDependency dep = new ChainDependency();
            dep.setStep(step);
            dep.setDependsOnStep(prerequis);
            return dependencyRepository.save(dep);
        }

        void creationAttendLaPublication(String code) throws Exception {
            Chain chain = chaineAvecUneEtape(code, "ANCIENNE");
            JobTrigger trigger = declencheur(chain);

            Long productionId = pendantUnePublication(chain, "NOUVELLE",
                    () -> triggerScheduler.fireNow(trigger, Instant.now()).getId());

            assertThat(nomsDesEtapesDesRuns(productionId)).containsExactly("NOUVELLE");
        }

        void relanceAttendLaPublication(String code) throws Exception {
            Chain chain = chaineAvecUneEtape(code, "ANCIENNE");
            ChainStep ancienne = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()).get(0);
            Production prod = new Production();
            prod.setChain(chain);
            prod.setDateProduction(LocalDate.now().minusDays(1));
            prod.setStatus(ProductionStatus.DONE_KO);
            Production terminee = productionRepository.save(prod);
            Run run = new Run();
            run.setProduction(terminee);
            run.setChainStep(ancienne);
            run.setJob(ancienne.getJob());
            run.setStatus(RunStatus.DONE_KO);
            run.setAttempt(1);
            runRepository.save(run);

            pendantUnePublication(chain, "NOUVELLE",
                    () -> operatorService.rerunProduction(terminee.getId(), "test").getId());

            // l'ancienne étape (retirée, elle avait un run) garde son run ; la nouvelle en reçoit un
            assertThat(nomsDesEtapesDesRuns(terminee.getId())).containsExactlyInAnyOrder("ANCIENNE", "NOUVELLE");
        }

        /**
         * Publie (remplace toutes les étapes par {@code nouvelle}) dans une transaction qui garde le verrou
         * {@link #TENUE_MS} ms après avoir écrit ; pendant ce temps {@code action} est lancée sur un autre
         * thread : elle doit attendre le commit de la publication.
         */
        private <T> T pendantUnePublication(Chain chain, String nouvelle, Supplier<T> action) throws Exception {
            Job job = jobRepository.findByApplicationIdOrderByName(chain.getApplication().getId()).get(0);
            DesignRequest req = new DesignRequest(0L, null,
                    List.of(new StepDesign("n", null, nouvelle, new JobDesign(job.getId(), null, null, null))),
                    List.of());
            CountDownLatch publiee = new CountDownLatch(1);
            CountDownLatch liberer = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> publication = pool.submit(() -> transactions.executeWithoutResult(t -> {
                    designService.publish(chain.getId(), req, "test");
                    publiee.countDown();
                    try {
                        liberer.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(publiee.await(10, TimeUnit.SECONDS)).as("publication écrite, verrou tenu").isTrue();

                Future<T> concurrente = pool.submit(action::get);
                assertThatThrownBy(() -> concurrente.get(TENUE_MS, TimeUnit.MILLISECONDS))
                        .as("l'action doit attendre le verrou de la chaîne")
                        .isInstanceOf(TimeoutException.class);

                liberer.countDown();
                publication.get(10, TimeUnit.SECONDS);
                return concurrente.get(10, TimeUnit.SECONDS);
            } finally {
                liberer.countDown();
                pool.shutdownNow();
            }
        }

        private List<String> nomsDesEtapesDesRuns(Long productionId) {
            return runRepository.findByProductionId(productionId).stream()
                    .map(r -> r.getChainStep().getName()).toList();
        }

        private Chain chaineAvecUneEtape(String code, String nomEtape) {
            Application app = new Application();
            app.setCode(code);
            app.setName(code);
            app = applicationRepository.save(app);
            Job job = new Job();
            job.setApplication(app);
            job.setName("j");
            job.setType(JobType.SHELL);
            job.setTaskPayload("echo ok");
            job = jobRepository.save(job);
            Chain chain = new Chain();
            chain.setApplication(app);
            chain.setName(code);
            chain = chainRepository.save(chain);
            ChainStep step = new ChainStep();
            step.setChain(chain);
            step.setJob(job);
            step.setName(nomEtape);
            stepRepository.save(step);
            return chain;
        }

        private JobTrigger declencheur(Chain chain) {
            JobTrigger trigger = new JobTrigger();
            trigger.setTargetType(TargetType.CHAIN);
            trigger.setTargetId(chain.getId());
            trigger.setScheduleType(ScheduleType.MANUAL);
            return triggerRepository.save(trigger);
        }
    }
}
