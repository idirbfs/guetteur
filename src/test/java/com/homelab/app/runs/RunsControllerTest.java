package com.homelab.app.runs;

import com.homelab.app.DroitsDeTest;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API {@code GET /runs} : forme JSON du contrat, erreurs 400, droits par portée (sécurité activée). */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-runs"})
class RunsControllerTest {

    private static final Instant BASE = Instant.parse("2032-03-01T10:00:00Z");

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired FixturesRuns fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationContext contexte;

    private org.springframework.test.web.servlet.request.RequestPostProcessor admin() {
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(j -> j.subject("chef-runs").claim("preferred_username", "chef-runs").claim("groups", java.util.List.of("ordonnanceur")));
    }

    private String periode() {
        return "du=" + BASE.minusSeconds(3600) + "&au=" + BASE.plusSeconds(3600);
    }

    private Run run(FixturesRuns.Contexte c, int s) {
        Run r = fixtures.run(c, RunStatus.DONE_OK);
        jdbc.update("update run set started_at = ?, ended_at = ? where id = ?", Timestamp.from(BASE.plusSeconds(s)),
                Timestamp.from(BASE.plusSeconds(s + 4)), r.getId());
        return r;
    }

    @Test
    void formeJsonDuContrat() throws Exception {
        var c = fixtures.contexte("RCT", JobType.SHELL);
        Run r = run(c, 10);
        jdbc.update("update run set exit_code = 0, retard_ms = 120, details = 'ok', instance_id = 'app-1', agent_id = null where id = ?", r.getId());
        var droits = admin();
        mvc.perform(get("/api/v1/runs?" + periode() + "&chaines=" + c.chaine().getId()).with(droits))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lignes.length()").value(1))
                .andExpect(jsonPath("$.suivant").value((Object) null))
                .andExpect(jsonPath("$.lignes[0].id").value(r.getId()))
                .andExpect(jsonPath("$.lignes[0].productionId").value(r.getProduction().getId()))
                .andExpect(jsonPath("$.lignes[0].dateProduction").value(r.getProduction().getDateProduction().toString()))
                .andExpect(jsonPath("$.lignes[0].chaineId").value(c.chaine().getId()))
                .andExpect(jsonPath("$.lignes[0].chaine").value(c.chaine().getName()))
                .andExpect(jsonPath("$.lignes[0].application").value(c.application().getCode()))
                .andExpect(jsonPath("$.lignes[0].environnement").isString())
                .andExpect(jsonPath("$.lignes[0].jobId").value(c.job().getId()))
                .andExpect(jsonPath("$.lignes[0].job").value(c.job().getName()))
                .andExpect(jsonPath("$.lignes[0].type").value("SHELL"))
                .andExpect(jsonPath("$.lignes[0].statut").value("DONE_OK"))
                .andExpect(jsonPath("$.lignes[0].tentative").value(1))
                .andExpect(jsonPath("$.lignes[0].debut").value(BASE.plusSeconds(10).toString()))
                .andExpect(jsonPath("$.lignes[0].fin").value(BASE.plusSeconds(14).toString()))
                .andExpect(jsonPath("$.lignes[0].dureeMs").value(4000))
                .andExpect(jsonPath("$.lignes[0].retardMs").value(120))
                .andExpect(jsonPath("$.lignes[0].codeSortie").value(0))
                .andExpect(jsonPath("$.lignes[0].agent").value((Object) null))
                .andExpect(jsonPath("$.lignes[0].instance").value("app-1"))
                .andExpect(jsonPath("$.lignes[0].extrait").value("ok"));
        // double préfixe
        mvc.perform(get("/api/runs?" + periode() + "&chaines=" + c.chaine().getId()).with(droits))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lignes.length()").value(1));
    }

    @Test
    void paginationParCurseurViaLApi() throws Exception {
        var c = fixtures.contexte("RCT", JobType.SHELL);
        run(c, 1);
        run(c, 2);
        run(c, 3);
        var droits = admin();
        String corps = mvc.perform(get("/api/v1/runs?" + periode() + "&chaines=" + c.chaine().getId() + "&taille=2").with(droits))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lignes.length()").value(2))
                .andExpect(jsonPath("$.suivant").isString())
                .andReturn().getResponse().getContentAsString();
        String curseur = com.jayway.jsonpath.JsonPath.read(corps, "$.suivant");
        mvc.perform(get("/api/v1/runs").param("du", BASE.minusSeconds(3600).toString()).param("au", BASE.plusSeconds(3600).toString())
                        .param("chaines", String.valueOf(c.chaine().getId())).param("taille", "2").param("curseur", curseur).with(droits))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lignes.length()").value(1))
                .andExpect(jsonPath("$.suivant").value((Object) null));
    }

    @Test
    void erreurs400() throws Exception {
        var droits = admin();
        mvc.perform(get("/api/v1/runs?taille=300").with(droits)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isString());
        mvc.perform(get("/api/v1/runs?taille=0").with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?taille=abc").with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?du=" + BASE + "&au=" + BASE).with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?du=" + BASE.plusSeconds(5) + "&au=" + BASE).with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?tri=hasard").with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?statuts=NOPE").with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?curseur=zzz").with(droits)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs?du=" + BASE.minusSeconds(8L * 86400) + "&au=" + BASE + "&detailsTexte=x").with(droits))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("7 jours")));
    }

    @Test
    void porteeLimiteeAUneApplicationNeVoitQueSesRuns() throws Exception {
        var a = fixtures.contexte("RCA", JobType.SHELL);
        var b = fixtures.contexte("RCB", JobType.SHELL);
        Run ra = run(a, 1);
        run(b, 2);
        var droits = new DroitsDeTest(contexte).utilisateur("lecteur-" + a.application().getCode(),
                a.application().getCode() + ":PRODUCTION:READ");
        mvc.perform(get("/api/v1/runs?" + periode() + "&applications=" + a.application().getCode() + "," + b.application().getCode()).with(droits))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lignes.length()").value(1))
                .andExpect(jsonPath("$.lignes[0].id").value(ra.getId()));
        mvc.perform(get("/api/v1/runs?" + periode() + "&chaines=" + b.chaine().getId()).with(droits))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lignes.length()").value(0));
    }

    @Test
    void porteeDeChaineEtDEnvironnement() throws Exception {
        var a = fixtures.contexte("RCC", JobType.SHELL);
        var b = fixtures.contexte("RCD", JobType.SHELL);
        Run ra = run(a, 1);
        run(b, 2);
        var parChaine = new DroitsDeTest(contexte).utilisateur("lecteur-app-" + a.chaine().getId(),
                "APP:" + a.chaine().getId() + ":PRODUCTION:READ");
        mvc.perform(get("/api/v1/runs?" + periode()).with(parChaine))
                .andExpect(jsonPath("$.lignes.length()").value(1)).andExpect(jsonPath("$.lignes[0].id").value(ra.getId()));
        String env = jdbc.queryForObject("select e.code from chain ch join environment e on e.id = ch.environment_id where ch.id = ?",
                String.class, a.chaine().getId());
        var parEnv = new DroitsDeTest(contexte).utilisateur("lecteur-env-" + a.chaine().getId(),
                "ENV:" + env + ":PRODUCTION:READ");
        mvc.perform(get("/api/v1/runs?" + periode() + "&chaines=" + a.chaine().getId() + "," + b.chaine().getId()).with(parEnv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lignes[?(@.id == " + ra.getId() + ")]").exists());
    }

    @Test
    void sansDroitDeLectureLaListeEstVide() throws Exception {
        var a = fixtures.contexte("RCE", JobType.SHELL);
        run(a, 1);
        var droits = new DroitsDeTest(contexte).utilisateur("sans-droit-runs");
        mvc.perform(get("/api/v1/runs?" + periode()).with(droits))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lignes.length()").value(0));
    }
}
