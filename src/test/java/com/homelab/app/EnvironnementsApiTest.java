package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.domain.Application;
import com.homelab.app.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API additive de la hiérarchie : environnements, applications d'un environnement, positions, jobs d'une chaîne. */
@SpringBootTest
@AutoConfigureMockMvc
class EnvironnementsApiTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired AuditLogRepository auditLogRepository;

    private Application app(String code) {
        Application a = new Application();
        a.setCode(code);
        a.setName(code);
        return applicationRepository.save(a);
    }

    private Environment env(String code) {
        return environmentRepository.save(new Environment(code));
    }

    private Chain chaine(Application a, Environment e, String nom) {
        Chain c = new Chain();
        c.setApplication(a);
        c.setEnvironment(e);
        c.setGroupe(a.getCode());
        c.setName(nom);
        return chainRepository.save(c);
    }

    private Job job(Application a, String nom, String description, JobType type) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, a));
        j.setName(nom);
        j.setDescription(description);
        j.setType(type);
        j.setTaskPayload("true");
        return jobRepository.save(j);
    }

    private void etape(Chain c, Job j, String nom, boolean retiree) {
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(j);
        s.setName(nom);
        s.setRetired(retiree);
        stepRepository.save(s);
    }

    @Test
    void listeDesEnvironnementsAvecNombreDApplications() throws Exception {
        Application a = app("EA-LIST");
        Environment e = env("EA-ENV-LIST");
        chaine(a, e, "un");
        chaine(a, e, "deux");
        mvc.perform(get("/api/v1/environments"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code=='EA-ENV-LIST')].applicationCount", contains(2)))
                .andExpect(jsonPath("$[?(@.code=='EA-ENV-LIST')].id", contains(e.getId().intValue())));
        mvc.perform(get("/api/environments")).andExpect(status().isOk()); // double mapping
    }

    @Test
    void applicationsDUnEnvironnementAvecEtatEtPosition() throws Exception {
        Application a = app("EA-APPS");
        Environment e = env("EA-ENV-APPS");
        Environment autre = env("EA-ENV-AUTRE");
        Chain b = chaine(a, e, "b-seconde");
        Chain c = chaine(a, e, "a-premiere");
        chaine(a, autre, "ailleurs");
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 3, 1));
        p.setStatus(ProductionStatus.DONE_OK);
        productionRepository.save(p);
        Production recente = new Production();
        recente.setChain(c);
        recente.setDateProduction(LocalDate.of(2026, 3, 2));
        recente.setStatus(ProductionStatus.DONE_KO);
        productionRepository.save(recente);

        mvc.perform(get("/api/v1/environments/" + e.getId() + "/applications"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(c.getId().intValue()))
                .andExpect(jsonPath("$[0].name").value("a-premiere"))
                .andExpect(jsonPath("$[0].groupe").value("EA-APPS"))
                .andExpect(jsonPath("$[0].etat").value("DONE_KO"))
                .andExpect(jsonPath("$[0].x").value(nullValue()))
                .andExpect(jsonPath("$[1].id").value(b.getId().intValue()))
                .andExpect(jsonPath("$[1].etat").value(nullValue()));
        mvc.perform(get("/api/v1/environments/999999/applications")).andExpect(status().isNotFound());
    }

    @Test
    void positionsEcritesLuesEtAuditees() throws Exception {
        Application a = app("EA-POS");
        Environment e = env("EA-ENV-POS");
        Chain c1 = chaine(a, e, "p1");
        Chain c2 = chaine(a, e, "p2");
        long version = chainRepository.currentVersion(c1.getId());
        mvc.perform(put("/api/v1/environments/" + e.getId() + "/positions").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Operator", "alice")
                        .content("[{\"id\":" + c1.getId() + ",\"x\":10.5,\"y\":-20},{\"id\":" + c2.getId() + ",\"x\":null,\"y\":null}]"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/environments/" + e.getId() + "/applications"))
                .andExpect(jsonPath("$[0].x").value(10.5))
                .andExpect(jsonPath("$[0].y").value(-20.0))
                .andExpect(jsonPath("$[1].x").value(nullValue()));
        // la position n'est pas une publication : la version de conception ne bouge pas
        assertThat(chainRepository.currentVersion(c1.getId())).isEqualTo(version);
        assertThat(auditLogRepository.findAll()).anyMatch(l -> "UPDATE_ENVIRONMENT_POSITIONS".equals(l.getAction())
                && ("environment " + e.getId()).equals(l.getTarget()) && "alice".equals(l.getWho()));
        // un save d'entité ne réécrit pas la position
        Chain relue = chainRepository.findById(c1.getId()).orElseThrow();
        relue.setDescription("modifiée");
        chainRepository.save(relue);
        assertThat(chainRepository.findById(c1.getId()).orElseThrow().getEnvX()).isEqualTo(10.5);
    }

    @Test
    void positionsInvalidesRefuseesSansRienEcrire() throws Exception {
        Application a = app("EA-POSKO");
        Environment e = env("EA-ENV-POSKO");
        Environment autre = env("EA-ENV-POSKO2");
        Chain c1 = chaine(a, e, "k1");
        Chain etrangere = chaine(a, autre, "k2");
        String url = "/api/v1/environments/" + e.getId() + "/positions";
        for (String corps : new String[]{
                "[{\"id\":" + c1.getId() + ",\"x\":1,\"y\":null}]",                       // x sans y
                "[{\"id\":" + c1.getId() + ",\"x\":100001,\"y\":0}]",                      // hors bornes
                "[{\"id\":" + c1.getId() + ",\"x\":1,\"y\":1},{\"id\":" + c1.getId() + ",\"x\":2,\"y\":2}]", // doublon
                "[{\"id\":" + c1.getId() + ",\"x\":1,\"y\":1},{\"id\":" + etrangere.getId() + ",\"x\":2,\"y\":2}]"}) { // autre environnement
            mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(corps)).andExpect(status().isBadRequest());
        }
        assertThat(chainRepository.findById(c1.getId()).orElseThrow().getEnvX()).isNull();
        mvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content("[{\"id\":987654,\"x\":1,\"y\":1}]"))
                .andExpect(status().isNotFound());
    }

    @Test
    void jobsDUneChainePagesRecherchesEtSansEtapesRetirees() throws Exception {
        Application a = app("EA-JOBS");
        Environment e = env("EA-ENV-JOBS");
        Chain c = chaine(a, e, "jc");
        Chain autre = chaine(a, e, "jc-autre");
        Job extract = job(a, "Extract", "charge le fichier", JobType.SHELL);
        Job load = job(a, "load", "ECRIT en base", JobType.SHELL);
        Job zebre = job(a, "zebre", null, JobType.SHELL);
        Job retire = job(a, "retire", null, JobType.SHELL);
        Job porte = job(a, "porte", null, JobType.GATE);
        Job ailleurs = job(a, "ailleurs", null, JobType.SHELL);
        etape(c, extract, "e1", false);
        etape(c, extract, "e1bis", false); // même job, deux étapes : une seule fois
        etape(c, load, "e2", false);
        etape(c, zebre, "e3", false);
        etape(c, retire, "e4", true);
        etape(c, porte, "e5", false);
        etape(autre, ailleurs, "e6", false);

        mvc.perform(get("/api/v1/chains/" + c.getId() + "/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].name", contains("Extract", "load", "zebre")));
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/jobs?page=1&size=2"))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].name").value("zebre"))
                .andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(2)).andExpect(jsonPath("$.total").value(3));
        mvc.perform(get("/api/chains/" + c.getId() + "/jobs?q=ecrit")) // casse ignorée, description
                .andExpect(jsonPath("$.items[*].name", contains("load")));
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/jobs?q=EXTRACT"))
                .andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/jobs?page=-1")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/chains/987654/jobs")).andExpect(status().isNotFound());
    }

    @Test
    void creationDeChaineDansUnEnvironnementEtParDefaut() throws Exception {
        Application a = app("EA-CREATE");
        Environment e = env("EA-ENV-CREATE");
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"nouvelle\",\"environmentId\":" + e.getId() + ",\"groupe\":\"ETIQ\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environmentId").value(e.getId().intValue()))
                .andExpect(jsonPath("$.groupe").value("ETIQ"));
        // doublon de nom dans le même environnement : 409
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"nouvelle\",\"environmentId\":" + e.getId() + "}"))
                .andExpect(status().isConflict());
        // sans environnement : _OLD_, groupe = code de l'ancienne application
        Long ancien = environmentRepository.findByCode("_OLD_").orElseThrow().getId();
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"par-defaut\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environmentId").value(ancien.intValue()))
                .andExpect(jsonPath("$.groupe").value("EA-CREATE"));
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"x\",\"environmentId\":987654}"))
                .andExpect(status().isNotFound());
        // le même nom reste permis dans un autre environnement
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"nouvelle\"}"))
                .andExpect(status().isOk());
        // dans _OLD_, le conflit se limite au même groupe : autre ancienne application = autorisé, même groupe = 409
        Application b = app("EA-CREATE-B");
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + b.getId() + ",\"name\":\"nouvelle\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + b.getId() + ",\"name\":\"nouvelle\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void suppressionDUnEnvironnementNonVideRefusee() throws Exception {
        Application a = app("EA-DEL");
        Environment e = env("EA-ENV-DEL");
        chaine(a, e, "d1");
        mvc.perform(delete("/api/v1/environments/" + e.getId())).andExpect(status().isConflict());
        Environment vide = env("EA-ENV-DEL-VIDE");
        mvc.perform(delete("/api/v1/environments/" + vide.getId())).andExpect(status().isOk());
    }
}
