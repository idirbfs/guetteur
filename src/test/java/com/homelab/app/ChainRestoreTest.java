package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ConnexionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Retour arrière : la version choisie est republiée comme NOUVELLE version (l'historique n'est jamais réécrit),
 * par la validation et l'application de la publication, avec ses gardes (version attendue, production en cours).
 */
class ChainRestoreTest extends AbstractVersionsTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    private static final String S1 = "S3CR3T-PREMIER";
    private static final String S2 = "S3CR3T-SECOND";
    private static final String W1 = "https://hooks.exemple/WH-PREMIER";
    private static final String W2 = "https://hooks.exemple/WH-SECOND";

    @Autowired ConnexionRepository connexionRepository;

    private static Map<String, Object> retour(long version) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("version", version);
        return c;
    }

    private Map<String, Object> retour(long version, String cle, Object valeur) {
        Map<String, Object> c = retour(version);
        c.put(cle, valeur);
        return c;
    }

    private long courante(Chain chain) {
        return chainRepository.currentVersion(chain.getId());
    }

    private String snapshotDe(Chain chain, long numero) {
        return versionRepository.findByChainIdAndNumero(chain.getId(), numero).orElseThrow().getSnapshot();
    }

    /** Rien n'a changé : version, instantanés et audit de restauration. */
    private void assertAucunEffet(Chain chain, long versionAttendue, int nbVersions) {
        assertThat(courante(chain)).isEqualTo(versionAttendue);
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).hasSize(nbVersions);
        assertThat(audits(chain, "RESTORE_CHAIN_VERSION")).isEmpty();
    }

    // ---- Cas nominal ----

    @Test
    void restaureLaVersion1CommeVersion3IdentiqueALaSource() throws Exception {
        Application app = application("RT-NOMINAL");
        Job j = job(app, "extraire", "echo 1", 60);
        Chain chain = chaine(app, "nominal");

        Map<String, Object> v1 = corps(0, "v1", List.of(
                        etape("a", null, "A", jobParId(j)),
                        etape("b", null, "B", jobParId(j)),
                        etape("c", null, "C", jobParId(j))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "c", "ON_SUCCESS")));
        v1.put("triggers", List.of(declencheurCron(chain, null, "0 0 2 * * *")));
        v1.put("variables", List.of(variableVoulue(null, "REGION", "eu", false),
                variableVoulue(null, "TOKEN", S1, true)));
        v1.put("alertRule", alerte(true, false, "2.0", W1));
        publierOk(chain, v1);
        List<ChainStep> abc = etapesActives(chain);
        JobTrigger t = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).get(0);
        Variable region = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().filter(v -> v.getName().equals("REGION")).findFirst().orElseThrow();
        Variable token = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().filter(v -> v.getName().equals("TOKEN")).findFirst().orElseThrow();

        // v2 : tout change (renommage, étape D, job modifié, condition, déclencheur, variables, alerte)
        Map<String, Object> v2 = corps(1, "v2", List.of(
                        etape("a", abc.get(0).getId(), "A", jobModifie(j, app, "extraire", "echo 2", 90)),
                        etape("b", abc.get(1).getId(), "B2", jobParId(j)),
                        etape("c", abc.get(2).getId(), "C", jobParId(j)),
                        etape("d", null, "D", jobNeuf(app, "neuf", "echo neuf", 30))),
                List.of(lien("a", "b", "ALWAYS"), lien("b", "c", "ON_SUCCESS"), lien("a", "d", "ON_FAILURE")));
        v2.put("triggers", List.of(declencheurCron(chain, t.getId(), "0 0 5 * * *")));
        v2.put("variables", List.of(variableVoulue(region.getId(), "REGION", "us", false),
                variableVoulue(token.getId(), "TOKEN", S2, true), variableVoulue(null, "AJOUT", "x", false)));
        v2.put("alertRule", alerte(true, true, "3.0", W2));
        publierOk(chain, v2);
        String source = snapshotDe(chain, 1);
        String v2Avant = snapshotDe(chain, 2);

        restaurer(chain, 1, retour(2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(3))
                .andExpect(jsonPath("$.restoredFrom").value(1))
                .andExpect(jsonPath("$.warnings.length()").value(0));

        assertThat(courante(chain)).isEqualTo(3);
        // le contenu de la nouvelle version est celui de la source, hors secret et webhook (conservés)
        JsonNode v3 = arbre(snapshotDe(chain, 3));
        JsonNode v1Inst = arbre(source);
        assertThat(v3.get("steps")).isEqualTo(v1Inst.get("steps"));
        assertThat(v3.get("jobs")).isEqualTo(v1Inst.get("jobs"));
        assertThat(v3.get("dependencies")).isEqualTo(v1Inst.get("dependencies"));
        assertThat(v3.get("triggers")).isEqualTo(v1Inst.get("triggers"));
        assertThat(v3.get("variables")).isEqualTo(v1Inst.get("variables"));
        assertThat(v3.get("alertRule")).isEqualTo(v1Inst.get("alertRule"));
        assertThat(snapshotDe(chain, 3)).isEqualTo(source);
        // l'historique n'est pas réécrit
        assertThat(snapshotDe(chain, 1)).isEqualTo(source);
        assertThat(snapshotDe(chain, 2)).isEqualTo(v2Avant);
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).hasSize(3);
        ChainVersion nouvelle = versionRepository.findByChainIdAndNumero(chain.getId(), 3L).orElseThrow();
        assertThat(nouvelle.getWho()).isEqualTo("bob");
        assertThat(nouvelle.getComment()).isEqualTo("Retour à la version 1");
        assertThat(nouvelle.getStatus()).isEqualTo("PUBLISHED");

        // base : conception de la v1 (D supprimée, job rétabli en place, secret et webhook conservés)
        assertThat(etapesActives(chain)).extracting(ChainStep::getName).containsExactly("A", "B", "C");
        assertThat(jobRepository.findById(j.getId()).orElseThrow().getTimeoutSeconds()).isEqualTo(60);
        assertThat(jobRepository.findById(j.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo 1");
        assertThat(variableRepository.findById(region.getId()).orElseThrow().getValue()).isEqualTo("eu");
        assertThat(variableRepository.findById(token.getId()).orElseThrow().getValue()).isEqualTo(S2);
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()))
                .extracting(Variable::getName).containsExactly("REGION", "TOKEN");
        AlertRule regle = alertRuleRepository.findById(chain.getId()).orElseThrow();
        assertThat(regle.isOnFailure()).isTrue();
        assertThat(regle.isOnOverrun()).isFalse();
        assertThat(regle.getOverrunFactor()).isEqualByComparingTo(new BigDecimal("2.0"));
        assertThat(regle.getWebhookUrl()).isEqualTo(W2);

        // audit : action dédiée, version source, auteur, aucune valeur sensible
        List<AuditLog> audits = audits(chain, "RESTORE_CHAIN_VERSION");
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0).getWho()).isEqualTo("bob");
        JsonNode details = arbre(audits.get(0).getDetails());
        assertThat(details.get("versionSource").asLong()).isEqualTo(1);
        assertThat(details.get("versionAvant").asLong()).isEqualTo(2);
        assertThat(details.get("versionApres").asLong()).isEqualTo(3);
        assertThat(textes(details.get("changes"))).contains("étape renommée : B2 → B", "étape supprimée : D");
        assertThat(audits.get(0).getDetails()).doesNotContain(S1).doesNotContain(S2).doesNotContain("hooks.exemple")
                .doesNotContain("echo 1").doesNotContain("echo 2");
        assertThat(audits(chain, "PUBLISH_CHAIN_DESIGN")).hasSize(2);

        // la liste le montre comme un retour arrière
        JsonNode item = lireOk(versions(chain)).get("items").get(0);
        assertThat(item.get("numero").asLong()).isEqualTo(3);
        assertThat(item.get("kind").asText()).isEqualTo("RESTORE");
        assertThat(item.get("restoredFrom").asLong()).isEqualTo(1);
        assertThat(item.get("current").asBoolean()).isTrue();
        assertThat(lireOk(versions(chain)).get("items").get(1).get("kind").asText()).isEqualTo("PUBLISH");
        // et la comparaison v1 / v3 est vide hors le secret et le webhook, invisibles
        assertThat(lireOk(versions(chain) + "/compare?from=1&to=3").get("identical").asBoolean()).isTrue();
    }

    @Test
    void commentaireFourniRemplaceLeCommentaireParDefaut() throws Exception {
        Application app = application("RT-COMMENT");
        Chain chain = chaine(app, "comment");
        publierABC(chain, job(app, "j"));

        restaurer(chain, 1, retour(1, "comment", "retour demandé par l'exploitation")).andExpect(status().isOk());

        assertThat(versionRepository.findByChainIdAndNumero(chain.getId(), 2L).orElseThrow().getComment())
                .isEqualTo("retour demandé par l'exploitation");
    }

    @Test
    void restaurerLaVersionCouranteCreeUneVersionSansChangement() throws Exception {
        Application app = application("RT-COURANTE");
        Chain chain = chaine(app, "courante");
        publierABC(chain, job(app, "j"));

        restaurer(chain, 1, retour(1)).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));

        assertThat(snapshotDe(chain, 2)).isEqualTo(snapshotDe(chain, 1));
        assertThat(arbre(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("changes")).isEmpty();
    }

    @Test
    void numerotationATrousLaVersionAttendueEstLaCourante() throws Exception {
        Application app = application("RT-TROUS");
        Chain chain = chaine(app, "trous");
        publierABC(chain, job(app, "j"));
        bumpHerite(chain); // version 2 sans instantané

        restaurer(chain, 1, retour(1)).andExpect(status().isConflict());
        restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()))
                .extracting(ChainVersion::getNumero).containsExactly(3L, 1L);
    }

    @Test
    void doubleMappingDesRoutes() throws Exception {
        Application app = application("RT-MAP");
        Chain chain = chaine(app, "mapping");
        publierABC(chain, job(app, "j"));

        mvc.perform(post("/api/chains/" + chain.getId() + "/versions/1/restore")
                        .contentType("application/json").content("{\"version\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(post("/api/v1/chains/" + chain.getId() + "/versions/1/restore")
                        .contentType("application/json").content("{\"version\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
    }

    // ---- Gardes ----

    @Test
    void versionPerimee409SansAucunEffet() throws Exception {
        Application app = application("RT-PERIMEE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "perimee");
        List<ChainStep> abc = publierABC(chain, job);
        publierOk(chain, corps(1, null, List.of(etape("a", abc.get(0).getId(), "A", jobParId(job))), List.of()));

        restaurer(chain, 1, retour(1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("modifiée ailleurs")));

        assertAucunEffet(chain, 2, 2);
        assertThat(etapesActives(chain)).hasSize(1);
    }

    @Test
    void productionEnCoursRefuse409() throws Exception {
        for (ProductionStatus statut : List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING)) {
            Application app = application("RT-PROD-" + statut);
            Job job = job(app, "j");
            Chain chain = chaine(app, "prod-" + statut);
            List<ChainStep> abc = publierABC(chain, job);
            publierOk(chain, corps(1, null, List.of(etape("a", abc.get(0).getId(), "A", jobParId(job))), List.of()));
            historique(chain, statut, abc.get(0));

            restaurer(chain, 1, retour(2)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("en cours")));

            assertAucunEffet(chain, 2, 2);
            assertThat(etapesActives(chain)).hasSize(1);
        }
        // une production terminée ne bloque pas
        Application app = application("RT-PROD-FINIE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "prod-finie");
        List<ChainStep> abc = publierABC(chain, job);
        historique(chain, ProductionStatus.DONE_OK, abc.get(0));
        restaurer(chain, 1, retour(1)).andExpect(status().isOk());
    }

    @Test
    void erreursDeSaisieEtCiblesInconnues() throws Exception {
        Application app = application("RT-400");
        Chain chain = chaine(app, "saisie");
        publierABC(chain, job(app, "j"));

        restaurer(chain, 1, new LinkedHashMap<>()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("version"));
        restaurer(chain, 1, retour(1, "comment", "x".repeat(501))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("comment"));
        restaurer(chain, 1, retour(1, "sharedJobs", "PEUT-ETRE")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("sharedJobs"));
        restaurer(chain, 42, retour(1)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/chains/999999/versions/1/restore").contentType("application/json")
                .content("{\"version\":1}")).andExpect(status().isNotFound());

        assertAucunEffet(chain, 1, 1);
    }

    // ---- Étapes retirées ----

    @Test
    void uneEtapeRetireeDepuisEstRecreeEtSonHistoriqueResteSurL_ancienne() throws Exception {
        Application app = application("RT-RETIREE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "retiree");
        publierOk(chain, corps(0, "v1", List.of(
                        etape("a", null, "A", jobParId(job)),
                        etape("b", null, "B", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS"))));
        ChainStep a = etapesActives(chain).get(0);
        ChainStep b = etapesActives(chain).get(1);
        historique(chain, ProductionStatus.DONE_OK, a, b);
        // v2 : B absente, elle a des runs : retirée
        publierOk(chain, corps(1, "v2", List.of(etape("a", a.getId(), "A", jobParId(job))), List.of()));
        assertThat(stepRepository.findById(b.getId()).orElseThrow().isRetired()).isTrue();

        restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));

        List<ChainStep> actives = etapesActives(chain);
        assertThat(actives).extracting(ChainStep::getName).containsExactly("A", "B");
        ChainStep nouvelleB = actives.get(1);
        assertThat(nouvelleB.getId()).isNotEqualTo(b.getId());
        // l'ancienne reste retirée avec son historique, le lien actif va de A à la nouvelle B
        assertThat(stepRepository.findById(b.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(runRepository.existsByChainStepId(b.getId())).isTrue();
        assertThat(dependencyRepository.findActiveByChainId(chain.getId())).hasSize(1)
                .allSatisfy(d -> {
                    assertThat(d.getDependsOnStep().getId()).isEqualTo(a.getId());
                    assertThat(d.getStep().getId()).isEqualTo(nouvelleB.getId());
                });
        JsonNode v3 = arbre(snapshotDe(chain, 3));
        assertThat(v3.at("/steps/1/id").asLong()).isEqualTo(nouvelleB.getId());
        assertThat(textes(arbre(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("changes")))
                .contains("étape ajoutée : B", "lien ajouté : A → B (ON_SUCCESS)");
    }

    // ---- Secrets et webhook ----

    @Test
    void secretConserveEtJamaisInvente() throws Exception {
        Application app = application("RT-SECRET");
        Job job = job(app, "j");
        Chain chain = chaine(app, "secret");
        Map<String, Object> v1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("variables", List.of(variableVoulue(null, "TOKEN", S1, true)));
        publierOk(chain, v1);
        Variable token = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()).get(0);
        // v2 : la valeur du secret change
        Map<String, Object> v2 = corps(1, null, List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(job))), List.of());
        v2.put("variables", List.of(variableVoulue(token.getId(), "TOKEN", S2, true)));
        publierOk(chain, v2);

        String reponse = restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        // la valeur actuelle est gardée : ni la valeur d'origine (inconnue), ni une valeur inventée
        assertThat(variableRepository.findById(token.getId()).orElseThrow().getValue()).isEqualTo(S2);
        assertThat(variableRepository.findById(token.getId()).orElseThrow().isSecret()).isTrue();
        assertThat(reponse).doesNotContain(S1).doesNotContain(S2);
        // une valeur fournie l'emporte sur l'actuelle
        restaurer(chain, 1, retour(3, "secretValues", Map.of("TOKEN", "FOURNI-0003"))).andExpect(status().isOk());
        assertThat(variableRepository.findById(token.getId()).orElseThrow().getValue()).isEqualTo("FOURNI-0003");
        assertThat(audits(chain, "RESTORE_CHAIN_VERSION")).allSatisfy(a ->
                assertThat(a.getDetails()).doesNotContain("FOURNI-0003").doesNotContain(S1).doesNotContain(S2));
    }

    @Test
    void secretSupprimeDepuisEstRedemande() throws Exception {
        Application app = application("RT-REDEMANDE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "redemande");
        Map<String, Object> v1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("variables", List.of(variableVoulue(null, "TOKEN", S1, true), variableVoulue(null, "REGION", "eu", false)));
        publierOk(chain, v1);
        Map<String, Object> v2 = corps(1, null, List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(job))), List.of());
        v2.put("variables", List.of());
        publierOk(chain, v2);

        // sans valeur : 400 qui nomme la variable, rien n'est écrit
        restaurer(chain, 1, retour(2)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("value"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("TOKEN")))
                .andExpect(jsonPath("$.problems[0].message")
                        .value(org.hamcrest.Matchers.containsString("secretValues")));
        assertAucunEffet(chain, 2, 2);
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())).isEmpty();

        // avec la valeur : recréée secrète ; une valeur fournie pour un nom inconnu est signalée, pas utilisée
        Map<String, String> valeurs = Map.of("TOKEN", "REDONNE-0004", "AUTRE", "x");
        String reponse = restaurer(chain, 1, retour(2, "secretValues", valeurs)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Variable> variables = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId());
        assertThat(variables).extracting(Variable::getName).containsExactly("REGION", "TOKEN");
        assertThat(variables.get(1).isSecret()).isTrue();
        assertThat(variables.get(1).getValue()).isEqualTo("REDONNE-0004");
        assertThat(reponse).doesNotContain("REDONNE-0004");
        assertThat(textes(arbre(reponse).get("warnings"))).hasSize(1);
        assertThat(textes(arbre(reponse).get("warnings")).get(0)).contains("AUTRE").doesNotContain("x\"");
        assertThat(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).doesNotContain("REDONNE-0004");
    }

    @Test
    void webhookJamaisModifie() throws Exception {
        Application app = application("RT-WEBHOOK");
        Job job = job(app, "j");
        Chain chain = chaine(app, "webhook");
        Map<String, Object> v1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("alertRule", alerte(true, false, "2.0", W1));
        publierOk(chain, v1);
        Map<String, Object> v2 = corps(1, null, List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(job))), List.of());
        v2.put("alertRule", alerte(false, true, "4.0", W2));
        publierOk(chain, v2);

        String reponse = restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        AlertRule regle = alertRuleRepository.findById(chain.getId()).orElseThrow();
        assertThat(regle.isOnFailure()).isTrue();
        assertThat(regle.isOnOverrun()).isFalse();
        assertThat(regle.getOverrunFactor()).isEqualByComparingTo(new BigDecimal("2.0"));
        assertThat(regle.getWebhookUrl()).as("l'URL actuelle est conservée").isEqualTo(W2);
        assertThat(arbre(reponse).get("warnings")).isEmpty();
        assertThat(reponse).doesNotContain("hooks.exemple");

        // la version d'origine n'avait pas de webhook, l'état actuel en a un : signalé, jamais effacé
        Application app2 = application("RT-WEBHOOK2");
        Job job2 = job(app2, "j");
        Chain chain2 = chaine(app2, "webhook2");
        Map<String, Object> w1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job2))), List.of());
        w1.put("alertRule", alerte(true, false, "2.0", null));
        publierOk(chain2, w1);
        Map<String, Object> w2 = corps(1, null, List.of(etape("a", etapesActives(chain2).get(0).getId(), "A",
                jobParId(job2))), List.of());
        w2.put("alertRule", alerte(true, false, "2.0", W2));
        publierOk(chain2, w2);
        String reponse2 = restaurer(chain2, 1, retour(2)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(alertRuleRepository.findById(chain2.getId()).orElseThrow().getWebhookUrl()).isEqualTo(W2);
        assertThat(textes(arbre(reponse2).get("warnings"))).hasSize(1);
        assertThat(textes(arbre(reponse2).get("warnings")).get(0)).containsIgnoringCase("webhook");
        assertThat(reponse2).doesNotContain("hooks.exemple");
    }

    @Test
    void instantaneSansRegleNeutraliseLaRegleActuelle() throws Exception {
        Application app = application("RT-SANSREGLE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "sansregle");
        publierOk(chain, corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of())); // v1 : pas de règle
        Map<String, Object> v2 = corps(1, null, List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(job))), List.of());
        v2.put("alertRule", alerte(true, true, "5.0", W1));
        publierOk(chain, v2);

        String reponse = restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        AlertRule regle = alertRuleRepository.findById(chain.getId()).orElseThrow(); // jamais supprimée
        assertThat(regle.isOnFailure()).isFalse();
        assertThat(regle.isOnOverrun()).isFalse();
        assertThat(regle.getOverrunFactor()).isEqualByComparingTo(new BigDecimal("2.0"));
        assertThat(regle.getWebhookUrl()).isEqualTo(W1);
        assertThat(textes(arbre(reponse).get("warnings"))).hasSize(1);

        // pas de règle avant, pas de règle après : la section n'est pas touchée
        Chain autre = chaine(app, "sansregle2");
        publierOk(autre, corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of()));
        restaurer(autre, 1, retour(1)).andExpect(status().isOk()).andExpect(jsonPath("$.warnings.length()").value(0));
        assertThat(alertRuleRepository.findById(autre.getId())).isEmpty();
    }

    // ---- Jobs ----

    @Test
    void jobPartageModifieDepuisSelonLaPolitique() throws Exception {
        Application app = application("RT-PARTAGE");
        Job partage = job(app, "partage", "echo P1", 60);
        Chain chain = chaine(app, "partage");
        Chain autre = chaine(app, "autre-chaine");
        publierOk(autre, corps(0, null, List.of(etape("x", null, "X", jobParId(partage))), List.of()));
        publierOk(chain, corps(0, "v1", List.of(etape("a", null, "A", jobParId(partage))), List.of()));
        // l'autre chaîne (ou un écran) modifie le job partagé : P2
        partage.setTaskPayload("echo P2");
        jobRepository.save(partage);
        publierOk(chain, corps(1, "v2", List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(partage))), List.of()));

        // défaut : refus qui nomme le job et l'autre chaîne, rien n'est écrit
        restaurer(chain, 1, retour(2)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.sharedJobs"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("partage")))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("autre-chaine")));
        assertAucunEffet(chain, 2, 2);
        assertThat(jobRepository.findById(partage.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo P2");

        // DUPLICATE : une copie rétablie sert cette étape, le job partagé reste intact
        restaurer(chain, 1, retour(2, "sharedJobs", "DUPLICATE")).andExpect(status().isOk());
        assertThat(jobRepository.findById(partage.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo P2");
        Job copie = etapesActives(chain).get(0).getJob();
        assertThat(copie.getId()).isNotEqualTo(partage.getId());
        assertThat(copie.getName()).isEqualTo("partage (copie)");
        assertThat(copie.getTaskPayload()).isEqualTo("echo P1");
        assertThat(textes(arbre(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("changes")))
                .contains("job dupliqué : partage → partage (copie)");

        // MODIFY : le job partagé est rétabli pour toutes les chaînes (v3 : le job de l'étape est la copie ;
        // on rejoue sur une autre chaîne dont l'étape garde le job partagé)
        Chain troisieme = chaine(app, "troisieme");
        publierOk(troisieme, corps(0, "v1", List.of(etape("a", null, "A", jobParId(partage))), List.of()));
        partage.setTaskPayload("echo P3");
        jobRepository.save(partage);
        publierOk(troisieme, corps(1, "v2", List.of(etape("a", etapesActives(troisieme).get(0).getId(), "A",
                jobParId(partage))), List.of()));
        // le job est utilisé par « autre-chaine » ET « troisieme » : P3 -> rétabli à P3 ? la v1 de « troisieme »
        // portait P2 (valeur au moment de sa publication) : MODIFY le remet à P2 pour toutes les chaînes
        restaurer(troisieme, 1, retour(2, "sharedJobs", "MODIFY")).andExpect(status().isOk());
        assertThat(jobRepository.findById(partage.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo P2");
        assertThat(textes(arbre(audits(troisieme, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("changes")))
                .anyMatch(l -> l.startsWith("job modifié pour toutes les chaînes : partage"));
    }

    @Test
    void jobPartageModifieEtAutreChaineEnCoursRefuse409() throws Exception {
        Application app = application("RT-PARTAGE-EC");
        Job partage = job(app, "partage", "echo P1", 60);
        Chain chain = chaine(app, "partage-ec");
        Chain autre = chaine(app, "autre-ec");
        publierOk(autre, corps(0, null, List.of(etape("x", null, "X", jobParId(partage))), List.of()));
        ChainStep x = etapesActives(autre).get(0);
        publierOk(chain, corps(0, "v1", List.of(etape("a", null, "A", jobParId(partage))), List.of()));
        partage.setTaskPayload("echo P2");
        jobRepository.save(partage);
        publierOk(chain, corps(1, "v2", List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(partage))), List.of()));
        historique(autre, ProductionStatus.RUNNING, x);

        restaurer(chain, 1, retour(2, "sharedJobs", "MODIFY")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("autre-ec")));

        assertAucunEffet(chain, 2, 2);
        assertThat(jobRepository.findById(partage.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo P2");
    }

    @Test
    void jobSupprimeDepuisEstRecree() throws Exception {
        Application app = application("RT-JOBSUPPR");
        Job j1 = job(app, "ancien-job", "echo ancien", 77);
        Job j2 = job(app, "autre-job", "echo autre", 60);
        Chain chain = chaine(app, "jobsuppr");
        publierOk(chain, corps(0, "v1", List.of(etape("a", null, "A", jobParId(j1))), List.of()));
        ChainStep a = etapesActives(chain).get(0);
        publierOk(chain, corps(1, "v2", List.of(etape("a", a.getId(), "A", jobParId(j2))), List.of()));
        jobRepository.deleteById(j1.getId()); // plus aucune étape ni run ne le référence

        restaurer(chain, 1, retour(2)).andExpect(status().isOk());

        Job recree = etapesActives(chain).get(0).getJob();
        assertThat(recree.getId()).isNotEqualTo(j1.getId());
        assertThat(recree.getName()).isEqualTo("ancien-job");
        assertThat(recree.getTaskPayload()).isEqualTo("echo ancien");
        assertThat(recree.getTimeoutSeconds()).isEqualTo(77);
        assertThat(recree.getApplication().getId()).isEqualTo(app.getId());
        assertThat(textes(arbre(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("changes")))
                .contains("job créé : ancien-job");
    }

    @Test
    void typeDeJobDisparuRefuse400() throws Exception {
        Application app = application("RT-TYPE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "type");
        publierABC(chain, job);
        String snapshot = snapshotDe(chain, 1).replace("\"type\":\"SHELL\"", "\"type\":\"TYPE_DISPARU\"");
        versionRepository.save(new ChainVersion(chain.getId(), 7L, snapshot, "alice", null, "PUBLISHED", Instant.now()));

        restaurer(chain, 7, retour(1)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.type"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("TYPE_DISPARU")));
        assertThat(courante(chain)).isEqualTo(1);
    }

    @Test
    void connexionDisparueEstUnAvertissement() throws Exception {
        Application app = application("RT-CONNEXION");
        Chain chain = chaine(app, "connexion");
        Map<String, Object> champs = champsDeJob(app, "requete", "{\"connexion\":\"base-absente\",\"sql\":\"select 1\"}", 60);
        champs.put("type", "SQL_SCRIPT");
        publierOk(chain, corps(0, null, List.of(etape("a", null, "A", Map.of("fields", champs))), List.of()));

        String reponse = restaurer(chain, 1, retour(1)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        assertThat(textes(arbre(reponse).get("warnings"))).hasSize(1);
        assertThat(textes(arbre(reponse).get("warnings")).get(0)).contains("base-absente").contains("requete");
        assertThat(arbre(audits(chain, "RESTORE_CHAIN_VERSION").get(0).getDetails()).get("warnings")).hasSize(1);

        // connexion recréée : plus d'avertissement
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName("base-absente");
        c.setType(ConnexionType.JDBC);
        c.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        connexionRepository.save(c);
        restaurer(chain, 1, retour(2)).andExpect(status().isOk()).andExpect(jsonPath("$.warnings.length()").value(0));
    }

    // ---- Déclencheurs ----

    @Test
    void declencheurExistantGardeSonDernierTirEtSupprimeEstRecree() throws Exception {
        Application app = application("RT-TRIGGER");
        Job job = job(app, "j");
        Chain chain = chaine(app, "trigger");
        Map<String, Object> v1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("triggers", List.of(declencheurCron(chain, null, "0 0 2 * * *"), declencheurCron(chain, null, "0 0 3 * * *")));
        publierOk(chain, v1);
        List<JobTrigger> ts = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId());
        JobTrigger garde = ts.get(0);
        JobTrigger supprime = ts.get(1);
        Instant tir = Instant.parse("2026-01-01T02:00:00Z");
        transactions.executeWithoutResult(t -> triggerRepository.markFired(garde.getId(), tir));
        // v2 : le premier change de cron, le second est supprimé
        Map<String, Object> v2 = corps(1, null, List.of(etape("a", etapesActives(chain).get(0).getId(), "A",
                jobParId(job))), List.of());
        v2.put("triggers", List.of(declencheurCron(chain, garde.getId(), "0 0 9 * * *")));
        publierOk(chain, v2);

        restaurer(chain, 1, retour(2)).andExpect(status().isOk());

        List<JobTrigger> apres = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId());
        assertThat(apres).extracting(JobTrigger::getCronExpression).containsExactlyInAnyOrder("0 0 2 * * *", "0 0 3 * * *");
        JobTrigger gardeApres = apres.stream().filter(t -> t.getId().equals(garde.getId())).findFirst().orElseThrow();
        assertThat(gardeApres.getLastFiredAt()).isEqualTo(tir); // le moteur ne rattrape rien
        JobTrigger recree = apres.stream().filter(t -> !t.getId().equals(garde.getId())).findFirst().orElseThrow();
        assertThat(recree.getId()).isNotEqualTo(supprime.getId());
        assertThat(recree.getLastFiredAt()).isNull();
    }

    // ---- Anciens instantanés ----

    @Test
    void ancienInstantaneSansSectionsLaisseLesSectionsInchangees() throws Exception {
        Application app = application("RT-ANCIEN");
        Job job = job(app, "j");
        Chain chain = chaine(app, "ancien");
        Map<String, Object> v1 = corps(0, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("triggers", List.of(declencheurCron(chain, null, "0 0 2 * * *")));
        v1.put("variables", List.of(variableVoulue(null, "GARDEE", "1", false)));
        v1.put("alertRule", alerte(true, false, "2.0", null));
        publierOk(chain, v1);
        // instantané de la version 5 au format E0 : étapes, jobs et liens seulement
        JsonNode complet = arbre(snapshotDe(chain, 1));
        String ancien = "{\"chain\":" + complet.get("chain") + ",\"steps\":[],\"jobs\":[],\"dependencies\":[]}";
        versionRepository.save(new ChainVersion(chain.getId(), 5L, ancien, "alice", null, "PUBLISHED", Instant.now()));

        restaurer(chain, 5, retour(1)).andExpect(status().isOk());

        assertThat(etapesActives(chain)).isEmpty();
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId())).hasSize(1);
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())).hasSize(1);
        assertThat(alertRuleRepository.findById(chain.getId())).isPresent();
    }

    @Test
    void restaurerEtapesSansSnapshotsDepuisUneListeVide() throws Exception {
        // v1 vide, v2 avec des étapes : restaurer v1 supprime tout (étapes sans runs)
        Application app = application("RT-VIDE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "vide");
        publierOk(chain, corps(0, null, List.of(), List.of()));
        publierOk(chain, corps(1, null, List.of(etape("a", null, "A", jobParId(job)),
                etape("b", null, "B", jobParId(job))), List.of(lien("a", "b", "ALWAYS"))));

        restaurer(chain, 1, retour(2)).andExpect(status().isOk());

        assertThat(etapesActives(chain)).isEmpty();
        assertThat(dependencyRepository.findActiveByChainId(chain.getId())).isEmpty();
        assertThat(new ArrayList<>(textes(arbre(snapshotDe(chain, 3)).get("steps")))).isEmpty();
    }
}
