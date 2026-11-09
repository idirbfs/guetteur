package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Publication d'une conception (PUT /chains/{id}/design) : verrou de version, refus pendant
 * l'exécution d'une production de la chaîne ou d'une chaîne partageant un job modifié.
 * L'application des étapes, jobs et liens fait l'objet d'autres tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChainDesignGuardTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired TransactionTemplate transactions;

    @Test
    void corpsVideSurChaineVideAccepte() throws Exception {
        Chain chain = chaine(application("DG-VIDE"), "vide");

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.steps.length()").value(0));

        assertThat(version(chain)).isEqualTo(1L);
    }

    @Test
    void doubleMappingDeLaPublication() throws Exception {
        Chain chain = chaine(application("DG-MAPPING"), "mapping");

        mvc.perform(put("/api/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"steps\":[],\"dependencies\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test
    void versionPerimeeRefusee409() throws Exception {
        Chain chain = chaine(application("DG-PERIME"), "perimee");
        incrementer(chain);
        incrementer(chain);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(
                        "La chaîne a été modifiée ailleurs (version attendue 1, actuelle 2)"));

        assertThat(version(chain)).isEqualTo(2L);
    }

    @Test
    void versionAbsenteRefusee400() throws Exception {
        Chain chain = chaine(application("DG-SANSVER"), "sans-version");

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"steps\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty())
                .andExpect(jsonPath("$.problems[0].field").value("version"))
                .andExpect(jsonPath("$.problems[0].message").isNotEmpty());

        assertThat(version(chain)).isZero();
    }

    @Test
    void chaineInconnue404() throws Exception {
        mvc.perform(put("/api/v1/chains/987654321/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void productionEnCoursRefusee409() throws Exception {
        Chain chain = chaine(application("DG-ENCOURS"), "en-cours");
        Production prod = production(chain, ProductionStatus.RUNNING);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("production " + prod.getId())))
                .andExpect(jsonPath("$.error").value(containsString("« en-cours »")));
    }

    @Test
    void productionEnAttenteRefusee409() throws Exception {
        Chain chain = chaine(application("DG-PENDING"), "en-attente");
        Production prod = production(chain, ProductionStatus.PENDING);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("production " + prod.getId())));
    }

    @Test
    void productionTermineeNeBloquePas() throws Exception {
        Chain chain = chaine(application("DG-TERMINEE"), "terminee");
        production(chain, ProductionStatus.DONE_OK);
        production(chain, ProductionStatus.DONE_KO, LocalDate.now().minusDays(1));
        production(chain, ProductionStatus.ABORTED, LocalDate.now().minusDays(2));

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk());
    }

    @Test
    void garde409NeBumpePasLaVersion() throws Exception {
        Chain chain = chaine(application("DG-ROLLBACK"), "rollback");
        production(chain, ProductionStatus.RUNNING);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isConflict());

        // le CAS de version a eu lieu avant la garde : la transaction annulée doit le défaire
        assertThat(version(chain)).isZero();
    }

    @Test
    void jobPartageUtiliseParChaineEnCoursRefuse409() throws Exception {
        Application app = application("DG-PARTAGE");
        Job partage = job(app, "job-partage");
        Chain editee = chaine(app, "editee");
        Chain autre = chaine(app, "autre");
        etape(editee, partage, "E1");
        etape(autre, partage, "A1");
        Production prod = production(autre, ProductionStatus.RUNNING);

        mvc.perform(put("/api/v1/chains/" + editee.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"steps\":[{\"ref\":\"s1\",\"name\":\"E1\",\"job\":{\"id\":"
                                + partage.getId() + ",\"confirmShared\":true,\"fields\":{\"applicationId\":"
                                + app.getId() + ",\"name\":\"job-partage\",\"type\":\"SHELL\","
                                + "\"taskPayload\":\"echo modifie\"}}}]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("production " + prod.getId())))
                .andExpect(jsonPath("$.error").value(containsString("« autre »")))
                .andExpect(jsonPath("$.error").value(containsString("« job-partage »")));

        assertThat(version(editee)).isZero();
    }

    @Test
    void modifierUnJobDUneAutreApplicationRefuse400MemeSiElleEstEnCours() throws Exception {
        // le job d'une autre application ne peut pas être modifié d'ici : 400 sur job.id, et non un 409
        // qui nommerait la chaîne (en cours) de cette autre application
        Application app = application("DG-AUTRE-APP");
        Application autreApp = application("DG-AUTRE-APP-2");
        Job etranger = job(autreApp, "job-etranger");
        Chain editee = chaine(app, "editee-app");
        Chain autre = chaine(autreApp, "chaine-etrangere");
        etape(autre, etranger, "A1");
        production(autre, ProductionStatus.RUNNING);

        mvc.perform(put("/api/v1/chains/" + editee.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"steps\":[{\"ref\":\"s1\",\"name\":\"E1\",\"job\":{\"id\":"
                                + etranger.getId() + ",\"confirmShared\":true,\"fields\":{\"applicationId\":"
                                + autreApp.getId() + ",\"name\":\"job-etranger\",\"type\":\"SHELL\","
                                + "\"taskPayload\":\"echo modifie\"}}}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.id"))
                .andExpect(jsonPath("$.problems[0].message").value(containsString("autre application")));

        assertThat(version(editee)).isZero();
        assertThat(jobRepository.findById(etranger.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo ok");
    }

    @Test
    void jobPartageNonModifieNeBloquePas() throws Exception {
        Application app = application("DG-PARTAGE-RO");
        Job partage = job(app, "job-lu");
        Chain editee = chaine(app, "editee-ro");
        Chain autre = chaine(app, "autre-ro");
        etape(autre, partage, "A1");
        production(autre, ProductionStatus.RUNNING);

        // job désigné par son id seul : utilisé tel quel, l'exécution de l'autre chaîne n'est pas concernée
        mvc.perform(put("/api/v1/chains/" + editee.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"steps\":[{\"ref\":\"s1\",\"name\":\"E1\",\"job\":{\"id\":"
                                + partage.getId() + "}}]}"))
                .andExpect(status().isOk());
    }

    @Test
    void usageDUnJobCompteLesChaines() throws Exception {
        Application app = application("DG-USAGE");
        Job partage = job(app, "job-usage");
        Chain c1 = chaine(app, "usage-1");
        Chain c2 = chaine(app, "usage-2");
        Chain c3 = chaine(app, "usage-3");
        etape(c1, partage, "U1");
        etape(c1, partage, "U1-bis");
        etape(c2, partage, "U2");
        ChainStep retiree = etape(c3, partage, "U3");
        retiree.setRetired(true);
        stepRepository.save(retiree);

        mvc.perform(get("/api/v1/jobs/" + partage.getId() + "/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains").value(2));
        mvc.perform(get("/api/jobs/" + partage.getId() + "/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chains").value(2));
    }

    @Test
    void modifierLaChaineNeReecritPasLaVersion() throws Exception {
        Chain chain = chaine(application("DG-STALE"), "stale");
        // entité lue avant une publication concurrente : elle porte la version 0
        Chain perimee = chainRepository.findById(chain.getId()).orElseThrow();
        incrementer(chain);

        perimee.setDescription("modifiée avec une entité périmée");
        chainRepository.save(perimee);
        assertThat(version(chain)).as("un save périmé ne doit pas faire reculer la version").isEqualTo(1L);

        mvc.perform(put("/api/v1/chains/" + chain.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + chain.getApplication().getId()
                                + ",\"name\":\"stale-renommee\"}"))
                .andExpect(status().isOk());
        assertThat(version(chain)).isEqualTo(1L);
    }

    @Test
    void doublePublicationSimultanee() throws Exception {
        verifierDoublePublication(mvc, applicationRepository, chainRepository, "DG-DOUBLE");
    }

    /**
     * Deux publications de la même version lancées ensemble (barrière) : exactement une passe,
     * l'autre reçoit 409. Le scénario est rejoué plusieurs fois pour multiplier les chevauchements.
     */
    static void verifierDoublePublication(MockMvc mvc, ApplicationRepository applicationRepository,
                                          ChainRepository chainRepository, String prefixe) throws Exception {
        Application app = new Application();
        app.setCode(prefixe);
        app.setName(prefixe);
        app = applicationRepository.save(app);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int tour = 0; tour < 8; tour++) {
                Chain chain = new Chain();
                chain.setApplication(app);
                chain.setName("double-" + tour);
                chain = chainRepository.save(chain);
                String url = "/api/v1/chains/" + chain.getId() + "/design";
                CyclicBarrier depart = new CyclicBarrier(2);
                List<Future<Integer>> appels = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    appels.add(pool.submit(() -> {
                        depart.await(5, TimeUnit.SECONDS);
                        return mvc.perform(put(url)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"version\":0}"))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuts = new ArrayList<>();
                for (Future<Integer> appel : appels) {
                    statuts.add(appel.get(30, TimeUnit.SECONDS));
                }
                assertThat(statuts).as("tour %d", tour).containsExactlyInAnyOrder(200, 409);
                assertThat(chainRepository.findById(chain.getId()).orElseThrow().getVersion())
                        .as("tour %d", tour).isEqualTo(1L);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- Jeu de données ----

    /** Publication concurrente simulée : incrément de version dans sa propre transaction. */
    private void incrementer(Chain chain) {
        transactions.executeWithoutResult(t -> chainRepository.bumpVersion(chain.getId()));
    }

    private long version(Chain chain) {
        return chainRepository.findById(chain.getId()).orElseThrow().getVersion();
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Chain chaine(Application app, String nom) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(nom);
        return chainRepository.save(chain);
    }

    private Job job(Application app, String nom) {
        Job job = new Job();
        job.setApplication(app);
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        return stepRepository.save(step);
    }

    private Production production(Chain chain, ProductionStatus statut) {
        return production(chain, statut, LocalDate.now());
    }

    private Production production(Chain chain, ProductionStatus statut, LocalDate date) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(date);
        prod.setStatus(statut);
        return productionRepository.save(prod);
    }
}
