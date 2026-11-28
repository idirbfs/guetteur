package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Placement libre : schéma V10, écriture des positions par la publication, lecture par les routes de
 * l'éditeur et du graphe d'exploitation, validation. Spec : {@code 2026-11-09-placement-libre-design.md}.
 */
class PlacementApiTest extends PlacementTestBase {

    @Autowired JdbcTemplate jdbc;

    // ---- Schéma ----

    @Test
    void positionFacultativeNulleParDefaut() {
        Environment app = application("PL-NULL");
        ChainStep step = etape(chaine(app, "nulle"), job(app, "j"), "A", null, null);

        ChainStep relue = relue(step);
        assertThat(relue.getPosX()).isNull();
        assertThat(relue.getPosY()).isNull();
    }

    @Test
    void positionConserveAvecSesDecimales() {
        Environment app = application("PL-DEC");
        ChainStep step = etape(chaine(app, "dec"), job(app, "j"), "A", 12.25, -40.5);

        assertThat(relue(step).getPosX()).isEqualTo(12.25);
        assertThat(relue(step).getPosY()).isEqualTo(-40.5);
    }

    @Test
    void laBaseRefuseUneDemiPositionOuHorsBornes() {
        Environment app = application("PL-CHECK");
        ChainStep step = etape(chaine(app, "check"), job(app, "j"), "A", null, null);
        String sql = "update chain_step set pos_x = ?, pos_y = ? where id = ?";

        assertThatThrownBy(() -> jdbc.update(sql, 1.0, null, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, null, 1.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, 100001.0, 0.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, 0.0, -100001.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, Double.NaN, 0.0, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(sql, 0.0, Double.POSITIVE_INFINITY, step.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update(sql, 100000.0, -100000.0, step.getId());
        assertThat(relue(step).getPosX()).isEqualTo(100000.0);
    }

    // ---- Aller-retour écriture / lecture ----

    @Test
    void positionsEcritesParLaPublicationEtRelues() throws Exception {
        Environment app = application("PL-ROUND");
        Job job = job(app, "j");
        Chain chain = chaine(app, "round");

        publier(chain, 0, List.of(
                        etapeNouvelle("a", "A", job, 120.5, -40.0),
                        etapeNouvelle("b", "B", job, 300.0, 80.0)),
                List.of(lien("a", "b", "ON_SUCCESS")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));

        mvcLireEtapes(chain, "")
                .andExpect(jsonPath("$[0].name").value("A"))
                .andExpect(jsonPath("$[0].x").value(120.5))
                .andExpect(jsonPath("$[0].y").value(-40.0))
                .andExpect(jsonPath("$[1].name").value("B"))
                .andExpect(jsonPath("$[1].x").value(300.0))
                .andExpect(jsonPath("$[1].y").value(80.0));
        List<ChainStep> etapes = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId());
        assertThat(etapes.get(0).getPosX()).isEqualTo(120.5);
        assertThat(etapes.get(1).getPosY()).isEqualTo(80.0);
    }

    @Test
    void positionAbsenteLaisseLaPositionInchangee() throws Exception {
        Environment app = application("PL-ABSENTE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "absente");
        ChainStep a = etape(chain, job, "A", 10.0, 20.0);
        ChainStep b = etape(chain, job, "B", null, null);

        // ancien client : renvoie la conception sans connaître le placement
        publier(chain, 0, List.of(etapeExistante(a, null, null), etapeExistante(b, null, null)), List.of())
                .andExpect(status().isOk());

        assertThat(relue(a).getPosX()).isEqualTo(10.0);
        assertThat(relue(a).getPosY()).isEqualTo(20.0);
        assertThat(relue(b).getPosX()).as("NULL conservé").isNull();
        assertThat(relue(b).getPosY()).isNull();
        mvcLireEtapes(chain, "")
                .andExpect(jsonPath("$[0].x").value(10.0))
                .andExpect(jsonPath("$[1].x").value(nullValue()))
                .andExpect(jsonPath("$[1].y").value(nullValue()));
    }

    @Test
    void positionNulleExpliciteEstUneAbsence() throws Exception {
        Environment app = application("PL-NULLEXP");
        Job job = job(app, "j");
        Chain chain = chaine(app, "nullexp");
        ChainStep a = etape(chain, job, "A", 10.0, 20.0);

        publierBrut(chain, "{\"version\":0,\"steps\":[{\"ref\":\"a\",\"id\":" + a.getId()
                + ",\"name\":\"A\",\"job\":{\"id\":" + job.getId() + "},\"x\":null,\"y\":null}]}")
                .andExpect(status().isOk());

        assertThat(relue(a).getPosX()).isEqualTo(10.0);
        assertThat(relue(a).getPosY()).isEqualTo(20.0);
    }

    @Test
    void bornesInclusesAcceptees() throws Exception {
        Environment app = application("PL-BORNES");
        Job job = job(app, "j");
        Chain chain = chaine(app, "bornes");

        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, 100000.0, -100000.0)), List.of())
                .andExpect(status().isOk());

        ChainStep a = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()).get(0);
        assertThat(a.getPosX()).isEqualTo(100000.0);
        assertThat(a.getPosY()).isEqualTo(-100000.0);
    }

    @Test
    void ecrireUnePositionNeTouchePasLesAutresChamps() throws Exception {
        Environment app = application("PL-AUTRES");
        Job job = job(app, "j");
        Chain chain = chaine(app, "autres");
        ChainStep a = etape(chain, job, "A", null, null);

        publier(chain, 0, List.of(etapeExistante(a, 5.0, 6.0)), List.of()).andExpect(status().isOk());

        ChainStep relue = relue(a);
        assertThat(relue.getName()).isEqualTo("A");
        assertThat(relue.getJob().getId()).isEqualTo(job.getId());
        assertThat(relue.isRetired()).isFalse();
    }

    // ---- Validation ----

    @Test
    void horsBornes400AvecLeProbleme() throws Exception {
        Environment app = application("PL-HB");
        Job job = job(app, "j");
        Chain chain = chaine(app, "hb");

        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, 100000.5, 0.0)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a"))
                .andExpect(jsonPath("$.problems[0].field").value("x"))
                .andExpect(jsonPath("$.problems[0].message").value(containsString("100000")));
        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, 0.0, -100001.0)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a"))
                .andExpect(jsonPath("$.problems[0].field").value("y"));

        assertThat(version(chain)).isZero();
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
    }

    @Test
    void nanEtInfiniRefusesCommeLesAutresValeursInvalides() throws Exception {
        Environment app = application("PL-NAN");
        Job job = job(app, "j");
        Chain chain = chaine(app, "nan");
        String etape = "{\"ref\":\"a\",\"name\":\"A\",\"job\":{\"id\":" + job.getId() + "},";

        for (String position : List.of("\"x\":\"NaN\",\"y\":1", "\"x\":1,\"y\":\"NaN\"", "\"x\":\"Infinity\",\"y\":1",
                "\"x\":1,\"y\":\"-Infinity\"", "\"x\":1e999,\"y\":1", "\"x\":1,\"y\":-1e999")) {
            publierBrut(chain, "{\"version\":0,\"steps\":[" + etape + position + "}]}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.problems[0].ref").value("a"))
                    .andExpect(jsonPath("$.problems[0].message").isNotEmpty());
        }

        assertThat(version(chain)).isZero();
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
    }

    @Test
    void positionIncompleteRefusee() throws Exception {
        Environment app = application("PL-DEMI");
        Job job = job(app, "j");
        Chain chain = chaine(app, "demi");

        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, 10.0, null)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a"))
                .andExpect(jsonPath("$.problems[0].field").value("y"))
                .andExpect(jsonPath("$.problems[0].message").value(containsString("x et y")));
        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, null, 10.0)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("x"));

        assertThat(version(chain)).isZero();
    }

    @Test
    void positionNonNumeriqueRefusee400() throws Exception {
        Environment app = application("PL-ABC");
        Job job = job(app, "j");
        Chain chain = chaine(app, "abc");

        publierBrut(chain, "{\"version\":0,\"steps\":[{\"ref\":\"a\",\"name\":\"A\",\"job\":{\"id\":" + job.getId()
                + "},\"x\":\"abc\",\"y\":1}]}")
                .andExpect(status().isBadRequest());

        assertThat(version(chain)).isZero();
    }

    @Test
    void problemesDePositionEtDAutresProblemesReunis() throws Exception {
        Environment app = application("PL-REUNIS");
        Job job = job(app, "j");
        Chain chain = chaine(app, "reunis");

        publier(chain, 0, List.of(
                        etapeNouvelle("a", "A", job, 1e6, 0.0),
                        etapeNouvelle("b", "B", job, 0.0, 0.0)),
                List.of(lien("a", "inconnue", "ON_SUCCESS")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(2));
    }

    @Test
    void etapeRetireeInterditeMemeAvecUnePosition() throws Exception {
        Environment app = application("PL-RETIRE-ID");
        Job job = job(app, "j");
        Chain chain = chaine(app, "retire-id");
        ChainStep a = etape(chain, job, "A", 1.0, 2.0);
        a.setRetired(true);
        stepRepository.save(a);

        publier(chain, 0, List.of(etapeExistante(a, 9.0, 9.0)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("id"));

        assertThat(relue(a).getPosX()).isEqualTo(1.0);
    }

    // ---- Étapes retirées ----

    @Test
    void etapeRetireeGardeSaPositionEnBaseSansLaRenvoyer() throws Exception {
        Environment app = application("PL-RETIREE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "retiree");
        ChainStep gardee = etape(chain, job, "GARDEE", 10.0, 20.0);
        ChainStep partante = etape(chain, job, "PARTANTE", 30.0, 40.0);
        runs(production(chain, ProductionStatus.DONE_OK), RunStatus.DONE_OK, gardee, partante);

        publier(chain, 0, List.of(etapeExistante(gardee, null, null)), List.of()).andExpect(status().isOk());

        assertThat(relue(partante).isRetired()).isTrue();
        assertThat(relue(partante).getPosX()).as("position conservée en base").isEqualTo(30.0);
        assertThat(relue(partante).getPosY()).isEqualTo(40.0);
        mvcLireEtapes(chain, "?includeRetired=true")
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("GARDEE"))
                .andExpect(jsonPath("$[0].x").value(10.0))
                .andExpect(jsonPath("$[1].name").value("PARTANTE"))
                .andExpect(jsonPath("$[1].retired").value(true))
                .andExpect(jsonPath("$[1].x").value(nullValue()))
                .andExpect(jsonPath("$[1].y").value(nullValue()));
        mvcLireEtapes(chain, "").andExpect(jsonPath("$.length()").value(1));
    }

    // ---- Lectures : éditeur, graphe d'exploitation, routes ----

    @Test
    void grapheDExploitationLitLesPositionsDansLesRuns() throws Exception {
        Environment app = application("PL-GRAPHE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "graphe");
        ChainStep a = etape(chain, job, "A", 50.0, 60.0);
        ChainStep b = etape(chain, job, "B", null, null);
        Production prod = production(chain, ProductionStatus.DONE_OK);
        runs(prod, RunStatus.DONE_OK, a, b);

        mvc.perform(get("/api/v1/productions/" + prod.getId() + "/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.chainStep.name=='A')].chainStep.x").value(50.0))
                .andExpect(jsonPath("$[?(@.chainStep.name=='A')].chainStep.y").value(60.0))
                .andExpect(jsonPath("$[?(@.chainStep.name=='B')].chainStep.x").value(contains(nullValue())));
    }

    @Test
    void doubleMappingDesRoutesInchange() throws Exception {
        Environment app = application("PL-ROUTES");
        Job job = job(app, "j");
        Chain chain = chaine(app, "routes");

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("version", 0, "steps",
                                List.of(etapeNouvelle("a", "A", job, 7.0, 8.0))))))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].x").value(7.0));
        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].y").value(8.0));
    }

    @Test
    void lAncienEcranEtapesNeTouchePasLesPositions() throws Exception {
        Environment app = application("PL-HERITE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "herite");
        ChainStep a = etape(chain, job, "A", 11.0, 22.0);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/steps/" + a.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + job.getId() + ",\"name\":\"A2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x").value(11.0))
                .andExpect(jsonPath("$.y").value(22.0));

        assertThat(relue(a).getPosX()).isEqualTo(11.0);

        mvc.perform(post("/api/v1/chains/" + chain.getId() + "/steps")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + job.getId() + ",\"name\":\"Neuve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x").value(nullValue()));
    }

    private ResultActions mvcLireEtapes(Chain chain, String requete)
            throws Exception {
        return mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps" + requete))
                .andExpect(status().isOk());
    }
}
