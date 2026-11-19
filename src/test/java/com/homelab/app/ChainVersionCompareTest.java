package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Comparaison structurée de deux versions : ajouts, suppressions, modifications de chaque section. */
class ChainVersionCompareTest extends AbstractVersionsTest {

    @Test
    void comparaisonDeToutesLesSections() throws Exception {
        Application app = application("VC-TOUT");
        Job j = job(app, "extraire", "echo ok", 60);
        Chain chain = chaine(app, "tout");

        // v1 : A -> B -> C, un déclencheur, deux variables (dont un secret), une règle d'alerte
        Map<String, Object> v1 = corps(0, "v1", List.of(
                        etape("a", null, "A", jobParId(j)),
                        etape("b", null, "B", jobParId(j)),
                        etape("c", null, "C", jobParId(j))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "c", "ON_SUCCESS")));
        v1.put("triggers", List.of(declencheurCron(chain, null, "0 0 2 * * *")));
        v1.put("variables", List.of(variableVoulue(null, "REGION", "eu", false),
                variableVoulue(null, "TOKEN", "S3CRET", true)));
        v1.put("alertRule", alerte(true, false, "2.0", "https://hooks.exemple/W"));
        publierOk(chain, v1);
        List<ChainStep> abc = etapesActives(chain);
        Long idA = abc.get(0).getId();
        Long idB = abc.get(1).getId();
        JobTrigger t1 = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).get(0);
        Variable region = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().filter(v -> v.getName().equals("REGION")).findFirst().orElseThrow();

        // v2 : B renommée B2, C retirée, D ajoutée (job neuf), job j modifié, liens, déclencheurs, variables, alerte
        Map<String, Object> v2 = corps(1, "v2", List.of(
                        etape("a", idA, "A", jobModifie(j, app, "extraire", "echo ok2", 90)),
                        etape("b", idB, "B2", jobParId(j)),
                        etape("d", null, "D", jobNeuf(app, "neuf", "echo neuf", 30))),
                List.of(lien("a", "b", "ALWAYS"), lien("a", "d", "ON_FAILURE")));
        v2.put("triggers", List.of(declencheurCron(chain, t1.getId(), "0 0 3 * * *"),
                declencheurCron(chain, null, "0 30 4 * * *")));
        v2.put("variables", List.of(variableVoulue(region.getId(), "REGION", "us", false),
                variableVoulue(null, "NOUVELLE", "x", false)));
        v2.put("alertRule", alerte(false, true, "3.0", "https://hooks.exemple/W"));
        publierOk(chain, v2);
        Job neuf = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).stream()
                .filter(x -> x.getName().equals("neuf")).findFirst().orElseThrow();

        JsonNode c = lireOk(versions(chain) + "/compare?from=1&to=2");

        assertThat(c.get("from").asLong()).isEqualTo(1);
        assertThat(c.get("to").asLong()).isEqualTo(2);
        assertThat(c.get("identical").asBoolean()).isFalse();
        assertThat(c.get("payloadsMasked").asBoolean()).isFalse();
        assertThat(c.get("unavailable")).isEmpty();
        assertThat(c.at("/chain/changes")).isEmpty();

        // étapes
        assertThat(noms(c.at("/steps/added"), "name")).containsExactly("D");
        assertThat(noms(c.at("/steps/removed"), "name")).containsExactly("C");
        JsonNode b = c.at("/steps/modified/0");
        assertThat(c.at("/steps/modified")).hasSize(1);
        assertThat(b.get("key").asText()).isEqualTo(String.valueOf(idB));
        assertThat(b.get("label").asText()).isEqualTo("B2");
        assertThat(b.at("/changes/0/field").asText()).isEqualTo("name");
        assertThat(b.at("/changes/0/from").asText()).isEqualTo("B");
        assertThat(b.at("/changes/0/to").asText()).isEqualTo("B2");

        // jobs
        assertThat(noms(c.at("/jobs/added"), "name")).containsExactly("neuf");
        assertThat(c.at("/jobs/added/0/id").asLong()).isEqualTo(neuf.getId());
        assertThat(c.at("/jobs/removed")).isEmpty();
        JsonNode jm = c.at("/jobs/modified/0");
        assertThat(jm.get("label").asText()).isEqualTo("extraire");
        assertThat(champs(jm)).containsExactlyInAnyOrder("taskPayload", "timeoutSeconds");
        assertThat(valeur(jm, "timeoutSeconds", "from")).isEqualTo("60");
        assertThat(valeur(jm, "timeoutSeconds", "to")).isEqualTo("90");
        assertThat(valeur(jm, "taskPayload", "to")).isEqualTo("echo ok2");

        // liens : A -> B passe à ALWAYS, B -> C disparaît, A -> D apparaît
        assertThat(c.at("/dependencies/added")).hasSize(1);
        assertThat(c.at("/dependencies/added/0/stepName").asText()).isEqualTo("D");
        assertThat(c.at("/dependencies/added/0/dependsOnStepName").asText()).isEqualTo("A");
        assertThat(c.at("/dependencies/added/0/condition").asText()).isEqualTo("ON_FAILURE");
        assertThat(c.at("/dependencies/removed")).hasSize(1);
        assertThat(c.at("/dependencies/removed/0/stepName").asText()).isEqualTo("C");
        assertThat(c.at("/dependencies/removed/0/dependsOnStepName").asText()).isEqualTo("B");
        assertThat(c.at("/dependencies/modified")).hasSize(1);
        assertThat(c.at("/dependencies/modified/0/label").asText()).isEqualTo("A → B2");
        assertThat(valeur(c.at("/dependencies/modified/0"), "condition", "from")).isEqualTo("ON_SUCCESS");
        assertThat(valeur(c.at("/dependencies/modified/0"), "condition", "to")).isEqualTo("ALWAYS");

        // déclencheurs
        assertThat(c.at("/triggers/added")).hasSize(1);
        assertThat(c.at("/triggers/added/0/cronExpression").asText()).isEqualTo("0 30 4 * * *");
        assertThat(c.at("/triggers/removed")).isEmpty();
        assertThat(c.at("/triggers/modified")).hasSize(1);
        assertThat(c.at("/triggers/modified/0/key").asText()).isEqualTo(String.valueOf(t1.getId()));
        assertThat(valeur(c.at("/triggers/modified/0"), "cronExpression", "from")).isEqualTo("0 0 2 * * *");
        assertThat(valeur(c.at("/triggers/modified/0"), "cronExpression", "to")).isEqualTo("0 0 3 * * *");

        // variables (appariées par nom) : le secret n'a jamais de valeur
        assertThat(noms(c.at("/variables/added"), "name")).containsExactly("NOUVELLE");
        assertThat(noms(c.at("/variables/removed"), "name")).containsExactly("TOKEN");
        assertThat(c.at("/variables/removed/0").has("value")).isFalse();
        assertThat(c.at("/variables/modified")).hasSize(1);
        assertThat(c.at("/variables/modified/0/key").asText()).isEqualTo("REGION");
        assertThat(valeur(c.at("/variables/modified/0"), "value", "from")).isEqualTo("eu");
        assertThat(valeur(c.at("/variables/modified/0"), "value", "to")).isEqualTo("us");

        // règle d'alerte
        assertThat(c.at("/alertRule/changed").asBoolean()).isTrue();
        assertThat(c.at("/alertRule/from/onFailure").asBoolean()).isTrue();
        assertThat(c.at("/alertRule/to/onOverrun").asBoolean()).isTrue();
        assertThat(champs(c.get("alertRule"))).containsExactlyInAnyOrder("onFailure", "onOverrun", "overrunFactor");
        assertThat(c.toString()).doesNotContain("S3CRET").doesNotContain("hooks.exemple");

        // sens inverse : ajoutés et retirés s'échangent
        JsonNode inverse = lireOk(versions(chain) + "/compare?from=2&to=1");
        assertThat(noms(inverse.at("/steps/added"), "name")).containsExactly("C");
        assertThat(noms(inverse.at("/steps/removed"), "name")).containsExactly("D");
        assertThat(valeur(inverse.at("/variables/modified/0"), "value", "from")).isEqualTo("us");
    }

    @Test
    void memeVersionDeuxFoisEstIdentique() throws Exception {
        Application app = application("VC-MEME");
        Chain chain = chaine(app, "meme");
        publierABC(chain, job(app, "j"));

        JsonNode c = lireOk(versions(chain) + "/compare?from=1&to=1");

        assertThat(c.get("identical").asBoolean()).isTrue();
        for (String section : List.of("steps", "jobs", "dependencies", "triggers", "variables")) {
            assertThat(c.at("/" + section + "/added")).as(section).isEmpty();
            assertThat(c.at("/" + section + "/removed")).as(section).isEmpty();
            assertThat(c.at("/" + section + "/modified")).as(section).isEmpty();
        }
        assertThat(c.at("/alertRule/changed").asBoolean()).isFalse();
    }

    @Test
    void publicationSansChangementDonneDeuxVersionsIdentiques() throws Exception {
        Application app = application("VC-NEUTRE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "neutre");
        List<ChainStep> abc = publierABC(chain, job);
        publierOk(chain, corps(1, null, List.of(
                        etape("a", abc.get(0).getId(), "A", jobParId(job)),
                        etape("b", abc.get(1).getId(), "B", jobParId(job)),
                        etape("c", abc.get(2).getId(), "C", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "c", "ON_SUCCESS"))));

        assertThat(lireOk(versions(chain) + "/compare?from=1&to=2").get("identical").asBoolean()).isTrue();
    }

    @Test
    void ancienInstantaneSansSectionsDeclareLesSectionsNonComparables() throws Exception {
        Application app = application("VC-ANCIEN");
        Job job = job(app, "j");
        Chain chain = chaine(app, "ancien");
        // v1 au format E0 (avant les sections) : ni triggers, ni variables, ni alertRule
        String ancien = "{\"chain\":{\"id\":" + chain.getId() + ",\"name\":\"ancien\"},\"steps\":[],\"jobs\":[],"
                + "\"dependencies\":[]}";
        versionRepository.save(new ChainVersion(chain.getId(), 1L, ancien, "alice", null, "PUBLISHED", Instant.now()));
        transactions.executeWithoutResult(t -> chainRepository.bumpVersion(chain.getId()));
        Map<String, Object> corps = corps(1, null, List.of(etape("a", null, "A", jobParId(job))), List.of());
        corps.put("variables", List.of(variableVoulue(null, "X", "1", false)));
        publierOk(chain, corps); // v2, format complet

        JsonNode c = lireOk(versions(chain) + "/compare?from=1&to=2");

        assertThat(textes(c.get("unavailable"))).containsExactly("triggers", "variables", "alertRule");
        assertThat(c.at("/variables/added")).isEmpty();
        assertThat(c.at("/alertRule/changed").asBoolean()).isFalse();
        assertThat(noms(c.at("/steps/added"), "name")).containsExactly("A");
        // la version complète lue seule n'a pas de section manquante
        assertThat(lireOk(versions(chain) + "/compare?from=2&to=2").get("unavailable")).isEmpty();
    }

    @Test
    void etapeSupprimeeEtRecreeApparaitCommeRetireeEtAjoutee() throws Exception {
        Application app = application("VC-RECREE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "recree");
        List<ChainStep> abc = publierABC(chain, job);
        // A et B gardées, C supprimée puis recréée sous le même nom dans la même publication : nouvel id
        publierOk(chain, corps(1, null, List.of(
                        etape("a", abc.get(0).getId(), "A", jobParId(job)),
                        etape("b", abc.get(1).getId(), "B", jobParId(job)),
                        etape("c", null, "C", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "c", "ON_SUCCESS"))));

        JsonNode c = lireOk(versions(chain) + "/compare?from=1&to=2");

        assertThat(noms(c.at("/steps/added"), "name")).containsExactly("C");
        assertThat(noms(c.at("/steps/removed"), "name")).containsExactly("C");
        assertThat(c.at("/steps/added/0/id").asLong()).isNotEqualTo(c.at("/steps/removed/0/id").asLong());
    }

    @Test
    void renommageDeLaChaineEstDansLaSectionChain() throws Exception {
        Application app = application("VC-NOM");
        Job job = job(app, "j");
        Chain chain = chaine(app, "ancien-nom");
        publierABC(chain, job);
        Chain c = chainRepository.findById(chain.getId()).orElseThrow();
        c.setName("nouveau-nom");
        chainRepository.save(c);
        publierOk(chain, corps(1, null, List.of(), List.of()));

        JsonNode cmp = lireOk(versions(chain) + "/compare?from=1&to=2");

        assertThat(cmp.at("/chain/changes")).hasSize(1);
        assertThat(cmp.at("/chain/changes/0/field").asText()).isEqualTo("name");
        assertThat(cmp.at("/chain/changes/0/from").asText()).isEqualTo("ancien-nom");
        assertThat(cmp.at("/chain/changes/0/to").asText()).isEqualTo("nouveau-nom");
    }

    // ---- Outils ----

    private static List<String> noms(JsonNode tableau, String champ) {
        List<String> noms = new ArrayList<>();
        tableau.forEach(n -> noms.add(n.get(champ).asText()));
        return noms;
    }

    /** Noms des champs listés dans {@code changes} d'une modification (ou d'une section alertRule). */
    private static List<String> champs(JsonNode modification) {
        List<String> champs = new ArrayList<>();
        modification.get("changes").forEach(ch -> champs.add(ch.get("field").asText()));
        return champs;
    }

    private static String valeur(JsonNode modification, String champ, String cote) {
        for (JsonNode ch : modification.get("changes")) {
            if (ch.get("field").asText().equals(champ)) {
                return ch.get(cote).asText();
            }
        }
        throw new AssertionError("champ absent : " + champ);
    }
}
