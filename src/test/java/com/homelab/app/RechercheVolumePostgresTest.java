package com.homelab.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Recherche globale sur un volume de production (PostgreSQL réel) : 40 000 jobs, 200 applications, 20 000 variables,
 * 20 000 connexions, 5 000 calendriers. Chaque requête doit répondre en moins de 1500 ms (marge pour une machine chargée ; ~300 à 500 ms mesurés).
 */
@AutoConfigureMockMvc
class RechercheVolumePostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate j;

    /** Le PostgreSQL embarqué est partagé par toute la JVM : ne pas laisser 5 000 calendriers à matérialiser aux autres tests. */
    @AfterEach
    void nettoyer() {
        j.update("delete from calendar_opening where calendar_id in (select id from calendar where name like 'cal-vol-%')");
        j.update("delete from calendar_day where calendar_id in (select id from calendar where name like 'cal-vol-%')");
        j.update("delete from calendar where name like 'cal-vol-%'");
        j.update("delete from connexion where name like 'cx-vol-%'");
        j.update("delete from variable where name like 'VAR\\_%' and scope = 'CHAIN' and scope_id in (select id from chain where name like 'Chaîne volume%')");
        j.update("delete from job where name like 'job-vol-%'");
        j.update("delete from chain where name like 'Chaîne volume%'");
        j.update("delete from environment where code like 'VENV%'");
        j.update("delete from application where code like 'VOL%'");
    }

    @Test
    void rechercheRapideSurUnGrosVolume() throws Exception {
        j.update("insert into application (code, name) select 'VOL' || g, 'Vol ' || g from generate_series(1, 5) g");
        j.update("insert into environment (code) select 'VENV' || g from generate_series(1, 20) g");
        j.update("insert into chain (application_id, name, environment_id, groupe) "
                + "select (select min(id) from application where code like 'VOL%') + (g % 5), 'Chaîne volume ' || g, "
                + "(select min(id) from environment where code like 'VENV%') + (g % 20), 'VOL' || (g % 5) from generate_series(1, 200) g");
        j.update("insert into job (application_id, name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, enabled, chain_id) "
                + "select (select min(id) from application where code like 'VOL%'), 'job-vol-' || g, 'SHELL', 'echo ' || g, 60, 0, 10, true, "
                + "(select min(id) from chain where name like 'Chaîne volume%') + (g % 200) from generate_series(1, 40000) g");
        j.update("insert into variable (scope, scope_id, name, var_value, secret) "
                + "select 'CHAIN', (select min(id) from chain where name like 'Chaîne volume%') + (g % 200), 'VAR_' || g, 'v', false "
                + "from generate_series(1, 20000) g");
        j.update("insert into connexion (application_id, name, type, environment_id) "
                + "select (select min(id) from application where code like 'VOL%'), 'cx-vol-' || g, 'JDBC', "
                + "(select min(id) from environment where code like 'VENV%') from generate_series(1, 20000) g");
        j.update("insert into calendar (application_id, name, kind, environment_id) "
                + "select (select min(id) from application where code like 'VOL%'), 'cal-vol-' || g, 'STANDARD', "
                + "(select min(id) from environment where code like 'VENV%') from generate_series(1, 5000) g");
        j.execute("analyze");

        for (String q : new String[]{"job-vol-123", "JOB-VOL", "chaine volume 17", "cx-vol-9", "VAR_19", "xyz-introuvable"}) {
            mvc.perform(get("/api/v1/search").param("q", q)).andExpect(status().isOk()); // chauffe
            long t0 = System.nanoTime();
            mvc.perform(get("/api/v1/search").param("q", q).param("limit", "100")).andExpect(status().isOk());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.println("DUREE-RECHERCHE '" + q + "' : " + ms + " ms");
            assertThat(ms).as("recherche « " + q + " »").isLessThan(1500);
        }
        // l'index trigramme est utilisable par le motif (EXPLAIN, balayage séquentiel interdit : sur 40 000 lignes le
        // planificateur préfère à raison le balayage, l'index ne l'emporte que sur de plus gros volumes)
        for (String[] t : new String[][]{{"job", "idx_job_name_trgm"}, {"connexion", "idx_connexion_name_trgm"},
                {"calendar", "idx_calendar_name_trgm"}, {"variable", "idx_variable_name_trgm"}}) {
            String plan = j.execute((org.springframework.jdbc.core.ConnectionCallback<String>) c -> {
                try (var st = c.createStatement()) {
                    st.execute("set enable_seqscan = off");
                    var rs = st.executeQuery("explain select id from " + t[0] + " s where "
                            + com.homelab.app.web.RechercheService.sql("s.name") + " like '%xyz-introuvable%'");
                    StringBuilder b = new StringBuilder();
                    while (rs.next()) { b.append(rs.getString(1)).append('\n'); }
                    return b.toString();
                } finally {
                    try (var st = c.createStatement()) { st.execute("reset enable_seqscan"); }
                }
            });
            assertThat(plan).as("plan de " + t[0]).contains(t[1]);
        }
        mvc.perform(get("/api/v1/search").param("q", "job-vol-").param("limit", "20"))
                .andExpect(jsonPath("$.jobs", hasSize(20)));
    }
}
