package com.homelab.app.runs;

import com.homelab.app.DroitsDeTest;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API {@code GET /runs/statistiques} : forme JSON du contrat, erreurs 400, droits par portée (sécurité activée). */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-stats"})
class StatistiquesRunsControllerTest {

    private final Instant maintenant = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired FixturesRuns fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired CumulRuns cumul;
    @Autowired RunStateService runState;
    @Autowired LeaseService lease;
    @Autowired ApplicationContext contexte;

    @BeforeEach
    void leader() {
        jdbc.update("delete from scheduler_lease");
        lease.acquireEngineTick(60_000);
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(maintenant.minus(2, ChronoUnit.HOURS)));
        }
    }

    private RequestPostProcessor admin() {
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(j -> j.subject("chef-stats").claim("preferred_username", "chef-stats")
                        .claim("groups", java.util.List.of("ordonnanceur")));
    }

    private String periode() {
        return "du=" + maintenant.minusSeconds(3600) + "&au=" + maintenant;
    }

    private Run termine(FixturesRuns.Contexte c, RunStatus statut) {
        Run r = fixtures.run(c, RunStatus.RUNNING);
        runState.casRun(r.getId(), RunStatus.RUNNING, statut);
        jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = ?, retard_ms = 20 where id = ?",
                Timestamp.from(maintenant.minusSeconds(1800)), Timestamp.from(maintenant.minusSeconds(1796)),
                Timestamp.from(maintenant.minusSeconds(10)), r.getId());
        return r;
    }

    @Test
    void formeJsonDuContrat() throws Exception {
        var c = fixtures.contexte("SCT", JobType.SHELL);
        termine(c, RunStatus.DONE_OK);
        termine(c, RunStatus.DONE_KO);
        cumul.passer();
        mvc.perform(get("/api/v1/runs/statistiques?" + periode() + "&chaines=" + c.chaine().getId() + "&codeSortie=0").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indicateurs.total").value(2))
                .andExpect(jsonPath("$.indicateurs.ok").value(1))
                .andExpect(jsonPath("$.indicateurs.ko").value(1))
                .andExpect(jsonPath("$.indicateurs.sautes").value(0))
                .andExpect(jsonPath("$.indicateurs.arretes").value(0))
                .andExpect(jsonPath("$.indicateurs.tauxSucces").value(0.5))
                .andExpect(jsonPath("$.indicateurs.relances").value(0))
                .andExpect(jsonPath("$.indicateurs.dureeMoyMs").value(4000))
                .andExpect(jsonPath("$.indicateurs.dureeP50Ms").exists())
                .andExpect(jsonPath("$.indicateurs.dureeP95Ms").exists())
                .andExpect(jsonPath("$.indicateurs.dureeP99Ms").exists())
                .andExpect(jsonPath("$.indicateurs.dureeMaxMs").value(4000))
                .andExpect(jsonPath("$.indicateurs.retardMoyMs").value(20))
                .andExpect(jsonPath("$.indicateurs.retardP50Ms").exists())
                .andExpect(jsonPath("$.indicateurs.retardP95Ms").exists())
                .andExpect(jsonPath("$.indicateurs.retardP99Ms").exists())
                .andExpect(jsonPath("$.indicateurs.retardMaxMs").value(20))
                .andExpect(jsonPath("$.indicateurs.debitParMinute").isNumber())
                .andExpect(jsonPath("$.enCours.enAttente").value(0))
                .andExpect(jsonPath("$.enCours.enCours").value(0))
                .andExpect(jsonPath("$.enCours.parType").isMap())
                .andExpect(jsonPath("$.enCours.parAgent").isArray())
                .andExpect(jsonPath("$.enCours.parInstance").isArray())
                .andExpect(jsonPath("$.enCours.plusAncienDebut").doesNotExist())
                .andExpect(jsonPath("$.pas").value("MINUTE"))
                .andExpect(jsonPath("$.series[0].t").exists())
                .andExpect(jsonPath("$.series[0].ok").value(0))
                .andExpect(jsonPath("$.series[0].ko").value(0))
                .andExpect(jsonPath("$.series[0].sautes").value(0))
                .andExpect(jsonPath("$.series[0].arretes").value(0))
                .andExpect(jsonPath("$.series[0].demarres").value(0))
                .andExpect(jsonPath("$.series[0].dureeP50Ms").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.series[0].dureeP95Ms").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.series[0].retardP50Ms").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.series[0].retardP95Ms").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.repartitions.statut[0].cle").exists())
                .andExpect(jsonPath("$.repartitions.statut[0].libelle").exists())
                .andExpect(jsonPath("$.repartitions.statut[0].n").value(1))
                .andExpect(jsonPath("$.repartitions.type[0].cle").value("SHELL"))
                .andExpect(jsonPath("$.repartitions.environnement[0].cle").value(c.environnement().getCode()))
                .andExpect(jsonPath("$.repartitions.environnement").isArray())
                .andExpect(jsonPath("$.repartitions.agent").isArray())
                .andExpect(jsonPath("$.repartitions.instance").isArray())
                .andExpect(jsonPath("$.classements.jobsLongs[0].id").value(c.job().getId()))
                .andExpect(jsonPath("$.classements.jobsLongs[0].libelle").value(c.job().getName()))
                .andExpect(jsonPath("$.classements.jobsLongs[0].chaine").value(c.chaine().getName()))
                .andExpect(jsonPath("$.classements.jobsLongs[0].valeur").isNumber())
                .andExpect(jsonPath("$.classements.jobsLongs[0].n").value(2))
                .andExpect(jsonPath("$.classements.jobsEchecs[0].valeur").value(1))
                .andExpect(jsonPath("$.classements.jobsRetards").isArray())
                .andExpect(jsonPath("$.classements.jobsFrequents[0].valeur").value(2))
                .andExpect(jsonPath("$.classements.chainesEchecs[0].id").value(c.chaine().getId()))
                .andExpect(jsonPath("$.histogrammeDuree.bornesMs.length()").value(12))
                .andExpect(jsonPath("$.histogrammeDuree.bornesMs[0]").value(100))
                .andExpect(jsonPath("$.histogrammeDuree.bornesMs[10]").value(3600000))
                .andExpect(jsonPath("$.histogrammeDuree.bornesMs[11]").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.histogrammeDuree.nombres.length()").value(12))
                .andExpect(jsonPath("$.histogrammeRetard.bornesMs[0]").value(50))
                .andExpect(jsonPath("$.histogrammeRetard.nombres.length()").value(12))
                .andExpect(jsonPath("$.filtresIgnores[0]").value("codeSortie"));
    }

    @Test
    void memeReponseSurLesDeuxPrefixes() throws Exception {
        var c = fixtures.contexte("SCT", JobType.SHELL);
        termine(c, RunStatus.DONE_OK);
        cumul.passer();
        mvc.perform(get("/api/runs/statistiques?" + periode() + "&chaines=" + c.chaine().getId()).with(admin()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.indicateurs.total").value(1));
    }

    @Test
    void parametresInvalidesDonnent400() throws Exception {
        mvc.perform(get("/api/v1/runs/statistiques?du=" + maintenant + "&au=" + maintenant).with(admin()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").exists());
        mvc.perform(get("/api/v1/runs/statistiques?statuts=NOPE").with(admin())).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/runs/statistiques?chaines=abc").with(admin())).andExpect(status().isBadRequest());
    }

    @Test
    void porteeLimiteeAUneApplicationNeVoitQueSesRuns() throws Exception {
        var a = fixtures.contexte("SCA", JobType.SHELL);
        var b = fixtures.contexte("SCB", JobType.SHELL);
        termine(a, RunStatus.DONE_OK);
        termine(b, RunStatus.DONE_OK);
        termine(b, RunStatus.DONE_KO);
        fixtures.run(b, RunStatus.RUNNING);
        cumul.passer();
        var droits = new DroitsDeTest(contexte).utilisateur("lecteur-" + a.environnement().getCode(),
                a.environnement().getCode() + ":PRODUCTION:READ");
        String chaines = "&chaines=" + a.chaine().getId() + "," + b.chaine().getId();
        mvc.perform(get("/api/v1/runs/statistiques?" + periode() + chaines).with(droits))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indicateurs.total").value(1))
                .andExpect(jsonPath("$.repartitions.environnement.length()").value(1))
                .andExpect(jsonPath("$.repartitions.environnement[0].cle").value(a.environnement().getCode()))
                .andExpect(jsonPath("$.enCours.enCours").value(0));
        mvc.perform(get("/api/v1/runs/statistiques?" + periode() + chaines).with(admin()))
                .andExpect(jsonPath("$.indicateurs.total").value(3))
                .andExpect(jsonPath("$.enCours.enCours").value(1));
        var sansDroit = new DroitsDeTest(contexte).utilisateur("sans-droit-stats");
        mvc.perform(get("/api/v1/runs/statistiques?" + periode() + chaines).with(sansDroit))
                .andExpect(status().isOk()).andExpect(jsonPath("$.indicateurs.total").value(0));
    }
}
