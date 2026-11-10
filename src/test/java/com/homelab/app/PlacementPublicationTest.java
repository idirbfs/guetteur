package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Publication de simples déplacements : acceptée pendant une production, tracée à part (MOVE_CHAIN_STEPS),
 * sans instantané mais avec incrément de version ; une publication mixte suit les règles normales.
 */
class PlacementPublicationTest extends PlacementTestBase {

    // ---- Déplacement seul ----

    @Test
    void deplacementSeulAccepteQuandUneProductionTourne() throws Exception {
        Fixture f = fixture("PP-RUNNING");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 120.0, 80.0), etapeExistante(f.b, 300.0, 80.0)), liensDe(f))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.steps.length()").value(2));

        assertThat(relue(f.a).getPosX()).isEqualTo(120.0);
        assertThat(relue(f.b).getPosX()).isEqualTo(300.0);
        assertThat(version(f.chain)).isEqualTo(1L);
    }

    @Test
    void deplacementSeulAccepteQuandUneProductionEstEnAttente() throws Exception {
        Fixture f = fixture("PP-PENDING");
        production(f.chain, ProductionStatus.PENDING);

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f)).andExpect(status().isOk());

        assertThat(relue(f.a).getPosX()).isEqualTo(1.0);
    }

    @Test
    void deplacementSeulSansProductionEgalementTraceCommeDeplacement() throws Exception {
        Fixture f = fixture("PP-LIBRE");

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f)).andExpect(status().isOk());

        assertThat(audits(f.chain)).extracting(AuditLog::getAction).containsExactly("MOVE_CHAIN_STEPS");
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(f.chain.getId())).isEmpty();
    }

    @Test
    void deplacementSeulIncrementeLaVersionSansInstantane() throws Exception {
        Fixture f = fixture("PP-VERSION");

        publier(f.chain, 0, etapesDeplacees(f, 5.0, 6.0), liensDe(f)).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        publier(f.chain, 1, etapesDeplacees(f, 7.0, 8.0), liensDe(f)).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        assertThat(version(f.chain)).isEqualTo(2L);
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(f.chain.getId()))
                .as("aucun instantané : un déplacement n'est pas une version de conception").isEmpty();
    }

    @Test
    void deplacementAvecVersionPerimee409() throws Exception {
        Fixture f = fixture("PP-PERIME");
        publier(f.chain, 0, etapesDeplacees(f, 5.0, 6.0), liensDe(f)).andExpect(status().isOk());

        publier(f.chain, 0, etapesDeplacees(f, 7.0, 8.0), liensDe(f))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("modifiée ailleurs")));

        assertThat(relue(f.a).getPosX()).isEqualTo(5.0);
        assertThat(version(f.chain)).isEqualTo(1L);
    }

    @Test
    void unSeulDeplacementDEtapeSuffitEtLesAutresNeBougentPas() throws Exception {
        Fixture f = fixture("PP-UNE");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 10.0, 20.0), etapeExistante(f.b, 99.0, 98.0)), liensDe(f))
                .andExpect(status().isOk());

        AuditLog log = auditUnique(f.chain, "MOVE_CHAIN_STEPS");
        assertThat(textes(lire(log.getDetails()).get("changes")))
                .containsExactly("étape déplacée : B (30 ; 40 → 99 ; 98)");
        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
    }

    @Test
    void jobRenvoyeTelQuelOuAChampsIdentiquesNEstPasUneModification() throws Exception {
        Fixture f = fixture("PP-JOB");
        production(f.chain, ProductionStatus.RUNNING);
        Map<String, Object> champsIdentiques = new LinkedHashMap<>();
        champsIdentiques.put("applicationId", f.app.getId());
        champsIdentiques.put("name", "j");
        champsIdentiques.put("type", "SHELL");
        champsIdentiques.put("taskPayload", "echo ok");
        champsIdentiques.put("timeoutSeconds", 60);
        Map<String, Object> a = etapeExistante(f.a, 1.0, 1.0);
        a.put("job", Map.of("id", f.job.getId(), "fields", champsIdentiques));

        publier(f.chain, 0, List.of(a, etapeExistante(f.b, 30.0, 40.0)), liensDe(f)).andExpect(status().isOk());

        assertThat(relue(f.a).getPosX()).isEqualTo(1.0);
        assertThat(audits(f.chain)).extracting(AuditLog::getAction).containsExactly("MOVE_CHAIN_STEPS");
    }

    @Test
    void ordreDesEtapesDansLeCorpsNEstPasUnContenu() throws Exception {
        Fixture f = fixture("PP-ORDRE");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.b, 31.0, 40.0), etapeExistante(f.a, 10.0, 20.0)), liensDe(f))
                .andExpect(status().isOk());

        assertThat(relue(f.b).getPosX()).isEqualTo(31.0);
        auditUnique(f.chain, "MOVE_CHAIN_STEPS");
    }

    @Test
    void premierPlacementDUneEtapeSansPosition() throws Exception {
        Application app = application("PP-PLACE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "place");
        ChainStep a = etape(chain, job, "A", null, null);
        production(chain, ProductionStatus.RUNNING);

        publier(chain, 0, List.of(etapeExistante(a, 5.5, 6.0)), List.of()).andExpect(status().isOk());

        assertThat(relue(a).getPosX()).isEqualTo(5.5);
        assertThat(textes(lire(auditUnique(chain, "MOVE_CHAIN_STEPS").getDetails()).get("changes")))
                .containsExactly("étape placée : A (5.5 ; 6)");
    }

    // ---- Refus pendant une production ----

    @Test
    void publicationMixteRefuseeQuandUneProductionTourne() throws Exception {
        Fixture f = fixture("PP-MIXTE");
        Production prod = production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 1.0, 2.0), etapeExistante(f.b, 3.0, 4.0),
                        etapeNouvelle("c", "C", f.job, 5.0, 6.0)), liensDe(f))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("production " + prod.getId())));

        assertThat(relue(f.a).getPosX()).as("rien n'est écrit").isEqualTo(10.0);
        assertThat(version(f.chain)).isZero();
        assertThat(audits(f.chain)).isEmpty();
    }

    @Test
    void deplacementPlusRenommageRefuse() throws Exception {
        Fixture f = fixture("PP-RENOM");
        production(f.chain, ProductionStatus.RUNNING);
        Map<String, Object> a = etapeExistante(f.a, 1.0, 2.0);
        a.put("name", "A renommée");

        publier(f.chain, 0, List.of(a, etapeExistante(f.b, 30.0, 40.0)), liensDe(f))
                .andExpect(status().isConflict());

        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
        assertThat(relue(f.a).getName()).isEqualTo("A");
    }

    @Test
    void deplacementPlusChangementDeLienRefuse() throws Exception {
        Fixture f = fixture("PP-LIEN");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), List.of(lien(refDe(f.a), refDe(f.b), "ON_FAILURE")))
                .andExpect(status().isConflict());
        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), List.of())
                .andExpect(status().isConflict());

        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
        assertThat(version(f.chain)).isZero();
    }

    @Test
    void deplacementPlusRetraitDEtapeRefuse() throws Exception {
        Fixture f = fixture("PP-RETRAIT");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 1.0, 2.0)), List.of()).andExpect(status().isConflict());

        assertThat(relue(f.b)).isNotNull();
        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
    }

    @Test
    void deplacementPlusJobModifieRefuse() throws Exception {
        Fixture f = fixture("PP-JOBMOD");
        production(f.chain, ProductionStatus.RUNNING);
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", f.app.getId());
        champs.put("name", "j");
        champs.put("type", "SHELL");
        champs.put("taskPayload", "echo modifie");
        Map<String, Object> a = etapeExistante(f.a, 1.0, 2.0);
        a.put("job", Map.of("id", f.job.getId(), "fields", champs));

        publier(f.chain, 0, List.of(a, etapeExistante(f.b, 30.0, 40.0)), liensDe(f)).andExpect(status().isConflict());

        assertThat(jobRepository.findById(f.job.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo ok");
        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
    }

    @Test
    void deplacementPlusSectionRefuseMemeSiElleEstIdentique() throws Exception {
        Fixture f = fixture("PP-SECTION");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f),
                Map.of("alertRule", Map.of("onFailure", true)))
                .andExpect(status().isConflict());
        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f), Map.of("triggers", List.of()))
                .andExpect(status().isConflict());

        assertThat(relue(f.a).getPosX()).isEqualTo(10.0);
        assertThat(version(f.chain)).isZero();
    }

    @Test
    void sectionsSeulesRefuseesQuandUneProductionTourne() throws Exception {
        Fixture f = fixture("PP-SECSEULES");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, null, null, Map.of("variables", List.of())).andExpect(status().isConflict());
    }

    @Test
    void publicationSansAucunChangementRefuseeComme409Habituel() throws Exception {
        Fixture f = fixture("PP-NOOP");
        production(f.chain, ProductionStatus.RUNNING);

        // positions identiques à l'existant : ce n'est pas un déplacement
        publier(f.chain, 0, List.of(etapeExistante(f.a, 10.0, 20.0), etapeExistante(f.b, 30.0, 40.0)), liensDe(f))
                .andExpect(status().isConflict());
        // aucune position dans le corps
        publier(f.chain, 0, List.of(etapeExistante(f.a, null, null), etapeExistante(f.b, null, null)), liensDe(f))
                .andExpect(status().isConflict());
        // corps vide d'étapes sur une chaîne vide (comportement historique)
        Chain vide = chaine(f.app, "vide");
        production(vide, ProductionStatus.RUNNING);
        publier(vide, 0, List.of(), List.of()).andExpect(status().isConflict());
    }

    @Test
    void corpsInvalideAvecProductionEnCoursDonne409Comme409Habituel() throws Exception {
        Fixture f = fixture("PP-INVALIDE");
        production(f.chain, ProductionStatus.RUNNING);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 1e6, 2.0), etapeExistante(f.b, 30.0, 40.0)), liensDe(f))
                .andExpect(status().isConflict());
    }

    @Test
    void productionTermineeNeBloquePasUnePublicationMixte() throws Exception {
        Fixture f = fixture("PP-FINIE");
        production(f.chain, ProductionStatus.DONE_OK);

        publier(f.chain, 0, List.of(etapeExistante(f.a, 1.0, 2.0), etapeExistante(f.b, 3.0, 4.0),
                        etapeNouvelle("c", "C", f.job, 5.0, 6.0)), liensDe(f))
                .andExpect(status().isOk());
    }

    @Test
    void deplacementAutreChaineEnCoursNeBloquePas() throws Exception {
        Fixture f = fixture("PP-AUTRE");
        Chain autre = chaine(f.app, "autre");
        etape(autre, f.job, "X", null, null);
        production(autre, ProductionStatus.RUNNING);

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f)).andExpect(status().isOk());
    }

    // ---- Audit ----

    @Test
    void auditDuDeplacementDistinctEtLisible() throws Exception {
        Application app = application("PP-AUDIT");
        Job job = job(app, "j");
        Chain chain = chaine(app, "audit");
        ChainStep a = etape(chain, job, "A", 12.0, 40.0);
        ChainStep b = etape(chain, job, "B", null, null);
        ChainStep c = etape(chain, job, "C", 1.0, 1.0);
        production(chain, ProductionStatus.RUNNING);

        publierAvecCommentaire(chain, 0, "disposition en colonnes",
                List.of(etapeExistante(a, 120.0, 80.0), etapeExistante(b, 5.0, 6.0), etapeExistante(c, 1.0, 1.0)))
                .andExpect(status().isOk());

        AuditLog log = auditUnique(chain, "MOVE_CHAIN_STEPS");
        assertThat(log.getTarget()).isEqualTo("chain " + chain.getId());
        assertThat(log.getWho()).isEqualTo("alice");
        JsonNode details = lire(log.getDetails());
        assertThat(details.get("versionAvant").asLong()).isZero();
        assertThat(details.get("versionApres").asLong()).isEqualTo(1L);
        assertThat(details.get("comment").asText()).isEqualTo("disposition en colonnes");
        assertThat(textes(details.get("changes"))).containsExactly(
                "étape déplacée : A (12 ; 40 → 120 ; 80)",
                "étape placée : B (5 ; 6)");
    }

    @Test
    void auditSansCommentaireNeContientPasLaCle() throws Exception {
        Fixture f = fixture("PP-NOCOM");

        publier(f.chain, 0, etapesDeplacees(f, 1.0, 2.0), liensDe(f)).andExpect(status().isOk());

        assertThat(lire(auditUnique(f.chain, "MOVE_CHAIN_STEPS").getDetails()).has("comment")).isFalse();
    }

    @Test
    void publicationMixteTraceeCommePublicationAvecLesDeuxSortesDeChangements() throws Exception {
        Fixture f = fixture("PP-MIXTE-AUDIT");

        publier(f.chain, 0, List.of(etapeExistante(f.a, 1.0, 2.0), etapeExistante(f.b, 30.0, 40.0),
                        etapeNouvelle("c", "C", f.job, 5.0, 6.0)), liensDe(f))
                .andExpect(status().isOk());

        AuditLog log = auditUnique(f.chain, "PUBLISH_CHAIN_DESIGN");
        assertThat(textes(lire(log.getDetails()).get("changes"))).containsExactly(
                "étape ajoutée : C",
                "étape déplacée : A (10 ; 20 → 1 ; 2)");
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(f.chain.getId())).hasSize(1);
    }

    @Test
    void auditBorneA200Libelles() throws Exception {
        Application app = application("PP-MANY");
        Job job = job(app, "j");
        Chain chain = chaine(app, "many");
        List<Map<String, Object>> etapes = new ArrayList<>();
        for (int i = 0; i < 210; i++) {
            ChainStep s = etape(chain, job, "E" + i, null, null);
            etapes.add(etapeExistante(s, (double) i, (double) i));
        }

        publier(chain, 0, etapes, List.of()).andExpect(status().isOk());

        List<String> changes = textes(lire(auditUnique(chain, "MOVE_CHAIN_STEPS").getDetails()).get("changes"));
        assertThat(changes).hasSize(200);
        assertThat(changes.get(199)).isEqualTo("… 11 autres changements");
    }

    // ---- Instantané ----

    @Test
    void instantaneDUnePublicationDeContenuPorteLesPositions() throws Exception {
        Application app = application("PP-SNAP");
        Job job = job(app, "j");
        Chain chain = chaine(app, "snap");

        publier(chain, 0, List.of(etapeNouvelle("a", "A", job, 120.5, -40.0), etapeNouvelle("b", "B", job, null, null)),
                List.of()).andExpect(status().isOk());

        ChainVersion v = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0);
        JsonNode inst = lire(v.getSnapshot());
        assertThat(inst.at("/steps/0/name").asText()).isEqualTo("A");
        assertThat(inst.at("/steps/0/x").asDouble()).isEqualTo(120.5);
        assertThat(inst.at("/steps/0/y").asDouble()).isEqualTo(-40.0);
        assertThat(inst.at("/steps/1/name").asText()).isEqualTo("B");
        assertThat(inst.at("/steps/1").has("x")).as("clé présente").isTrue();
        assertThat(inst.at("/steps/1/x").isNull()).isTrue();
        assertThat(inst.at("/steps/1/y").isNull()).isTrue();
    }

    @Test
    void lInstantaneSuivantReprendLesPositionsDeplaceesEntreTemps() throws Exception {
        Fixture f = fixture("PP-SNAP2");
        publier(f.chain, 0, etapesDeplacees(f, 77.0, 78.0), liensDe(f)).andExpect(status().isOk());
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(f.chain.getId())).isEmpty();

        // publication de contenu : une étape en plus ; chain.version passe de 1 à 2 (pas de ligne n° 1)
        publier(f.chain, 1, List.of(etapeExistante(f.a, null, null), etapeExistante(f.b, null, null),
                        etapeNouvelle("c", "C", f.job, null, null)), liensDe(f))
                .andExpect(status().isOk());

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(f.chain.getId());
        assertThat(versions).extracting(ChainVersion::getNumero).containsExactly(2L);
        JsonNode inst = lire(versions.get(0).getSnapshot());
        assertThat(inst.at("/steps/0/x").asDouble()).isEqualTo(77.0);
        assertThat(inst.at("/steps/0/y").asDouble()).isEqualTo(78.0);
        assertThat(inst.at("/steps/1/x").asDouble()).as("B n'a pas bougé").isEqualTo(30.0);
    }

    // ---- Concurrence ----

    @Test
    void deuxDeplacementsSimultanesUnSeulPasseLAutreRecoit409() throws Exception {
        Application app = application("PP-CONCUR");
        Job job = job(app, "j");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int tour = 0; tour < 8; tour++) {
                Chain chain = chaine(app, "concur-" + tour);
                ChainStep a = etape(chain, job, "A", 0.0, 0.0);
                production(chain, ProductionStatus.RUNNING);
                CyclicBarrier depart = new CyclicBarrier(2);
                List<Future<Integer>> appels = new ArrayList<>();
                for (int i = 1; i <= 2; i++) {
                    double x = i * 100.0;
                    appels.add(pool.submit(() -> {
                        depart.await(5, TimeUnit.SECONDS);
                        return publier(chain, 0, List.of(etapeExistante(a, x, x)), List.of())
                                .andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuts = new ArrayList<>();
                for (Future<Integer> appel : appels) {
                    statuts.add(appel.get(30, TimeUnit.SECONDS));
                }
                assertThat(statuts).as("tour %d", tour).containsExactlyInAnyOrder(200, 409);
                assertThat(version(chain)).as("tour %d", tour).isEqualTo(1L);
                assertThat(relue(a).getPosX()).as("tour %d : la position du gagnant", tour)
                        .isIn(100.0, 200.0).isEqualTo(relue(a).getPosY());
                assertThat(audits(chain)).as("tour %d", tour).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- Jeu de données ----

    /** Chaîne A (10 ; 20) → B (30 ; 40), un job partagé, sans production. */
    private Fixture fixture(String code) {
        Application app = application(code);
        Job job = job(app, "j");
        Chain chain = chaine(app, "chaine-" + code);
        ChainStep a = etape(chain, job, "A", 10.0, 20.0);
        ChainStep b = etape(chain, job, "B", 30.0, 40.0);
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        return new Fixture(app, job, chain, a, b);
    }

    private record Fixture(Application app, Job job, Chain chain, ChainStep a, ChainStep b) {
    }

    private static String refDe(ChainStep step) {
        return "s" + step.getId();
    }

    private static List<Map<String, Object>> liensDe(Fixture f) {
        return List.of(lienEntre(f));
    }

    private static Map<String, Object> lienEntre(Fixture f) {
        return lien(refDe(f.a), refDe(f.b), "ON_SUCCESS");
    }

    /** A déplacée en (x ; y), B inchangée. */
    private static List<Map<String, Object>> etapesDeplacees(Fixture f, double x, double y) {
        return List.of(etapeExistante(f.a, x, y), etapeExistante(f.b, 30.0, 40.0));
    }

    private ResultActions publierAvecCommentaire(
            Chain chain, long version, String commentaire, List<Map<String, Object>> etapes) throws Exception {
        return publier(chain, version, etapes, List.of(), Map.of("comment", commentaire));
    }
}
