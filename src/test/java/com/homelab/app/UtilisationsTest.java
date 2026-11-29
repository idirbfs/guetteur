package com.homelab.app;

import com.homelab.app.agent.AgentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #282 : « utilisé par » des ressources, connexions, calendriers et agents. Les jobs actifs seulement (une étape retirée ne
 * compte pas), regroupés par environnement et application, avec le détail du lien.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UtilisationsTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired AgentService agents;

    private long insere(String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder cle = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c -> {
            var ps = c.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, cle);
        return cle.getKey().longValue();
    }

    private long chaine(long env, String nom) {
        return insere("insert into chain (environment_id, name) values (?, ?)", env, nom);
    }

    private long job(long chaine, String nom, String type, String payload, Long agent, boolean retiree) {
        long job = insere("insert into job (name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, enabled, "
                + "propager_erreur, chain_id, priorite, agent_id) values (?, ?, ?, 60, 0, 10, true, true, ?, 0, ?)",
                nom, type, payload, chaine, agent);
        insere("insert into chain_step (chain_id, job_id, name, order_hint, retired) values (?, ?, ?, 1, ?)", chaine, job, nom, retiree);
        return job;
    }

    /** Objets sans propriétaire créés par le test : retirés pour ne pas apparaître dans les listes des autres tests. */
    private final java.util.List<String> aRetirer = new java.util.ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void retirerLesObjetsGlobaux() {
        jdbc.update("delete from echeance_application where libelle = 'clôture'");
        jdbc.update("delete from job_trigger where calendar_id in (select id from calendar where name like ?)", "%-" + aRetirer.stream().findFirst().orElse("x"));
        for (String suffixe : aRetirer) {
            jdbc.update("delete from job_ressource where ressource_id in (select id from ressource where name = ?)", "pool-" + suffixe);
            jdbc.update("delete from ressource where name in (?, ?)", "pool-" + suffixe, "libre-" + suffixe);
            jdbc.update("delete from calendar where name = ?", "derive-" + suffixe);
            jdbc.update("delete from calendar where name = ?", "base-" + suffixe);
            jdbc.update("delete from connexion where name = ?", "cx-" + suffixe);
        }
        aRetirer.clear();
    }

    @Test
    void utilisationsDesQuatreObjetsParEnvironnementApplicationEtJob() throws Exception {
        String m = String.valueOf(System.nanoTime());
        aRetirer.add(m);
        long e1 = insere("insert into environment (code) values (?)", "UT1" + m.substring(m.length() - 9));
        long e2 = insere("insert into environment (code) values (?)", "UT2" + m.substring(m.length() - 9));
        long fact = chaine(e1, "facturation");
        long paie = chaine(e2, "paie");
        String cx = "cx-" + m;
        long agent = agents.creer("ag-" + m, null, null, "test").agent().getId();
        long j1 = job(fact, "extraction", "SQL_SCRIPT", "{\"connexion\":\"" + cx + "\",\"script\":\"select 1\"}", agent, false);
        long j3 = job(paie, "virements", "SQL_SCRIPT", "{\"connexion\":\"" + cx + "\"}", null, false);
        job(fact, "ancien", "SQL_SCRIPT", "{\"connexion\":\"" + cx + "\"}", agent, true); // étape retirée : ne compte pas
        long connexion = insere("insert into connexion (environment_id, name, type, created_at, updated_at) values "
                + "(NULL, ?, 'JDBC', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", cx);
        long ressource = insere("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at) "
                + "values (NULL, ?, 'QUOTA', 5, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", "pool-" + m);
        jdbc.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 2)", j1, ressource);
        jdbc.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 1)", j3, ressource);
        long base = insere("insert into calendar (environment_id, name, kind) values (NULL, ?, 'STANDARD')", "base-" + m);
        long derive = insere("insert into calendar (environment_id, name, kind, base_calendar_id) values (NULL, ?, 'EXCLUSIVE', ?)",
                "derive-" + m, base);
        insere("insert into job_trigger (target_type, target_id, schedule_type, cron_expression, calendar_id, enabled) "
                + "values ('CHAIN', ?, 'CRON', '0 0 3 * * *', ?, true)", fact, base);
        insere("insert into job_trigger (target_type, target_id, schedule_type, cron_expression, calendar_id, enabled) "
                + "values ('JOB', ?, 'CRON', '0 30 6 * * 1', ?, true)", j3, derive);
        insere("insert into echeance_application (chain_id, libelle, type, heure, decalage_jours, calendar_id) "
                + "values (?, 'clôture', 'HEURE', '18:00', 0, ?)", paie, base);

        // ressource : un job par environnement, avec la quantité
        mvc.perform(get("/api/v1/ressources/" + ressource + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].environnement").value("UT1" + m.substring(m.length() - 9)))
                .andExpect(jsonPath("$[0].applications[0].nom").value("facturation"))
                .andExpect(jsonPath("$[0].applications[0].jobs[0].nom").value("extraction"))
                .andExpect(jsonPath("$[0].applications[0].jobs[0].detail").value("quantité 2"))
                .andExpect(jsonPath("$[1].applications[0].jobs[0].detail").value("quantité 1"));
        mvc.perform(get("/api/v1/ressources")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id==" + ressource + ")].utilisePar.environnements.length()").value(2))
                .andExpect(jsonPath("$[?(@.id==" + ressource + ")].utilisePar.environnements[0].applications").value(1))
                .andExpect(jsonPath("$[?(@.id==" + ressource + ")].utilisePar.environnements[0].jobs").value(1));

        // connexion : le job retiré n'est pas compté
        mvc.perform(get("/api/v1/connexions/" + connexion + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].applications[0].jobs.length()").value(1))
                .andExpect(jsonPath("$[0].applications[0].jobs[0].nom").value("extraction"))
                .andExpect(jsonPath("$[0].applications[0].jobs[0].detail").value("job SQL_SCRIPT"));
        mvc.perform(get("/api/v1/connexions/" + connexion)).andExpect(status().isOk())
                .andExpect(jsonPath("$.utilisePar.environnements.length()").value(2));

        // agent : un seul job actif
        mvc.perform(get("/api/v1/agents/" + agent + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].applications[0].jobs.length()").value(1));
        mvc.perform(get("/api/v1/agents")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id==" + agent + ")].utilisePar.environnements[0].jobs").value(1));

        // calendrier : déclencheur d'application (sans job), dérivé via un déclencheur de job, échéance
        mvc.perform(get("/api/v1/calendars/" + base + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].applications[0].nom").value("facturation"))
                .andExpect(jsonPath("$[0].applications[0].detail").value("déclencheur CRON 03:00"))
                .andExpect(jsonPath("$[0].applications[0].jobs.length()").value(0))
                .andExpect(jsonPath("$[1].applications[0].detail").value(containsString("échéance « clôture »")))
                .andExpect(jsonPath("$[1].applications[0].jobs[0].nom").value("virements"))
                .andExpect(jsonPath("$[1].applications[0].jobs[0].detail")
                        .value("via le calendrier dérivé derive-" + m + " (déclencheur CRON 0 30 6 * * 1)"));
        mvc.perform(get("/api/v1/calendars/" + derive + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/v1/calendars")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id==" + base + ")].utilisePar.environnements.length()").value(2));

        // le résumé ne compte pas ce que l'objet n'a pas : une ressource inutilisée
        long libre = insere("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at) "
                + "values (NULL, ?, 'MUTEX', 1, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", "libre-" + m);
        mvc.perform(get("/api/v1/ressources/" + libre + "/utilisations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void lHeureDeCronEstLisibleOuRenduTelleQuelle() {
        assertThat(com.homelab.app.scheduler.UtilisationsService.heureDeCron("0 0 3 * * *")).isEqualTo("03:00");
        assertThat(com.homelab.app.scheduler.UtilisationsService.heureDeCron("0 15 14 * * *")).isEqualTo("14:15");
        assertThat(com.homelab.app.scheduler.UtilisationsService.heureDeCron("0 0 3 * * 1")).isEqualTo("0 0 3 * * 1");
        assertThat(com.homelab.app.scheduler.UtilisationsService.heureDeCron("30 2 * * *")).isEqualTo("02:30");
    }
}
