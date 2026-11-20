package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Lecture des versions : liste paginée, détail, 404, double mapping des routes, numérotation à trous. */
class ChainVersionReadTest extends AbstractVersionsTest {

    @Test
    void listeDeLaPlusRecenteALaPlusAncienne() throws Exception {
        Environment app = application("VR-LISTE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "liste");
        List<ChainStep> abc = publierABC(chain, job); // v1
        publierOk(chain, corps(1, "on retire C", List.of(
                        etape("a", abc.get(0).getId(), "A", jobParId(job)),
                        etape("b", abc.get(1).getId(), "B", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS")))); // v2
        publierOk(chain, corps(2, null, List.of(
                        etape("a", abc.get(0).getId(), "A", jobParId(job)),
                        etape("b", abc.get(1).getId(), "B2", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS")))); // v3

        JsonNode page = lireOk(versions(chain));

        assertThat(page.get("total").asLong()).isEqualTo(3);
        assertThat(page.get("page").asInt()).isZero();
        assertThat(page.get("size").asInt()).isEqualTo(50);
        assertThat(page.get("currentVersion").asLong()).isEqualTo(3);
        List<Long> numeros = new ArrayList<>();
        page.get("items").forEach(i -> numeros.add(i.get("numero").asLong()));
        assertThat(numeros).containsExactly(3L, 2L, 1L);

        JsonNode v3 = page.get("items").get(0);
        assertThat(v3.get("who").asText()).isEqualTo("alice");
        assertThat(v3.get("status").asText()).isEqualTo("PUBLISHED");
        assertThat(v3.get("kind").asText()).isEqualTo("PUBLISH");
        assertThat(v3.get("restoredFrom").isNull()).isTrue();
        assertThat(v3.get("comment").isNull()).isTrue();
        assertThat(v3.get("current").asBoolean()).isTrue();
        assertThat(v3.get("createdAt").asText()).isNotBlank();
        assertThat(textes(v3.get("changes"))).containsExactly("étape renommée : B → B2");
        assertThat(v3.get("changeCount").asInt()).isEqualTo(1);
        assertThat(v3.has("snapshot")).isFalse();

        JsonNode v2 = page.get("items").get(1);
        assertThat(v2.get("comment").asText()).isEqualTo("on retire C");
        assertThat(v2.get("current").asBoolean()).isFalse();
        assertThat(textes(v2.get("changes"))).containsExactly("étape supprimée : C");
        assertThat(textes(page.get("items").get(2).get("changes")))
                .containsExactly("étape ajoutée : A", "étape ajoutée : B", "étape ajoutée : C",
                        "lien ajouté : A → B (ON_SUCCESS)", "lien ajouté : B → C (ON_SUCCESS)");
    }

    @Test
    void paginationEtBornes() throws Exception {
        Environment app = application("VR-PAGE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "pages");
        for (long v = 0; v < 3; v++) {
            publierOk(chain, corps(v, null, List.of(etape("a", v == 0 ? null : etapesActives(chain).get(0).getId(),
                    "A" + v, jobParId(job))), List.of()));
        }

        JsonNode p0 = lireOk(versions(chain) + "?page=0&size=2");
        assertThat(p0.get("items")).hasSize(2);
        assertThat(p0.get("items").get(0).get("numero").asLong()).isEqualTo(3);
        assertThat(p0.get("total").asLong()).isEqualTo(3);
        assertThat(p0.get("size").asInt()).isEqualTo(2);
        JsonNode p1 = lireOk(versions(chain) + "?page=1&size=2");
        assertThat(p1.get("items")).hasSize(1);
        assertThat(p1.get("items").get(0).get("numero").asLong()).isEqualTo(1);
        assertThat(lireOk(versions(chain) + "?page=5&size=2").get("items")).isEmpty();
        assertThat(lireOk(versions(chain) + "?size=500").get("size").asInt()).isEqualTo(200);

        lire(versions(chain) + "?page=-1").andExpect(status().isBadRequest());
        lire(versions(chain) + "?size=0").andExpect(status().isBadRequest());
    }

    @Test
    void changesBornesADixDansLaListeEtCompletsDansLeDetail() throws Exception {
        Environment app = application("VR-DIX");
        Job job = job(app, "j");
        Chain chain = chaine(app, "dix");
        List<Map<String, Object>> etapes = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            etapes.add(etape("s" + i, null, "S" + i, jobParId(job)));
        }
        publierOk(chain, corps(0, null, etapes, List.of()));

        JsonNode item = lireOk(versions(chain)).get("items").get(0);
        assertThat(item.get("changeCount").asInt()).isEqualTo(12);
        assertThat(item.get("changes")).hasSize(10);
        JsonNode detail = lireOk(versions(chain) + "/1");
        assertThat(detail.get("changeCount").asInt()).isEqualTo(12);
        assertThat(detail.get("changes")).hasSize(12);
    }

    @Test
    void detailDUneVersionPorteLInstantane() throws Exception {
        Environment app = application("VR-DETAIL");
        Job job = job(app, "extraire", "echo hello", 90);
        Chain chain = chaine(app, "detail");
        List<ChainStep> abc = publierABC(chain, job);

        JsonNode v1 = lireOk(versions(chain) + "/1");

        assertThat(v1.get("numero").asLong()).isEqualTo(1);
        assertThat(v1.get("who").asText()).isEqualTo("alice");
        assertThat(v1.get("comment").asText()).isEqualTo("initiale");
        assertThat(v1.get("kind").asText()).isEqualTo("PUBLISH");
        assertThat(v1.get("current").asBoolean()).isTrue();
        assertThat(v1.get("payloadsMasked").asBoolean()).isFalse();
        JsonNode inst = v1.get("snapshot");
        assertThat(inst.at("/chain/name").asText()).isEqualTo("detail");
        assertThat(inst.get("steps")).hasSize(3);
        assertThat(inst.at("/steps/0/id").asLong()).isEqualTo(abc.get(0).getId());
        assertThat(inst.get("dependencies")).hasSize(2);
        assertThat(inst.at("/jobs/0/taskPayload").asText()).isEqualTo("echo hello");
        // même contenu que la ligne en base
        ChainVersion enBase = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0);
        assertThat(inst).isEqualTo(arbre(enBase.getSnapshot()));
    }

    @Test
    void chaineOuVersionInconnue404() throws Exception {
        Environment app = application("VR-404");
        Job job = job(app, "j");
        Chain chain = chaine(app, "inconnue");
        publierABC(chain, job);

        lire("/api/v1/chains/999999/versions").andExpect(status().isNotFound());
        lire("/api/v1/chains/999999/versions/1").andExpect(status().isNotFound());
        lire("/api/v1/chains/999999/versions/compare?from=1&to=2").andExpect(status().isNotFound());
        lire(versions(chain) + "/42").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("42")));
        lire(versions(chain) + "/compare?from=1&to=42").andExpect(status().isNotFound());
        lire(versions(chain) + "/compare?from=42&to=1").andExpect(status().isNotFound());
        // la version d'une autre chaîne n'est pas lisible par ici
        Chain autre = chaine(app, "autre");
        publierABC(autre, jobDe(autre, "j-autre", "echo ok", 60));
        lire(versions(autre) + "/1").andExpect(status().isOk());
        Chain vide = chaine(app, "vide");
        lire(versions(vide) + "/1").andExpect(status().isNotFound());
        lire(versions(vide)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void parametresDeComparaisonObligatoires() throws Exception {
        Environment app = application("VR-PARAM");
        Chain chain = chaine(app, "param");
        lire(versions(chain) + "/compare?from=1").andExpect(status().isBadRequest());
        lire(versions(chain) + "/compare?to=1").andExpect(status().isBadRequest());
        lire(versions(chain) + "/compare").andExpect(status().isBadRequest());
    }

    @Test
    void doubleMappingDesRoutes() throws Exception {
        Environment app = application("VR-MAP");
        Job job = job(app, "j");
        Chain chain = chaine(app, "mapping");
        publierABC(chain, job);

        for (String prefixe : List.of("/api/v1/chains/", "/api/chains/")) {
            lire(prefixe + chain.getId() + "/versions").andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1));
            lire(prefixe + chain.getId() + "/versions/1").andExpect(status().isOk())
                    .andExpect(jsonPath("$.numero").value(1));
            lire(prefixe + chain.getId() + "/versions/compare?from=1&to=1").andExpect(status().isOk())
                    .andExpect(jsonPath("$.identical").value(true));
        }
    }

    @Test
    void numerotationATrousApresUnEcranHerite() throws Exception {
        Environment app = application("VR-TROUS");
        Job job = job(app, "j");
        Chain chain = chaine(app, "trous");
        publierABC(chain, job); // v1
        bumpHerite(chain);      // v2 sans instantané
        bumpHerite(chain);      // v3 sans instantané
        publierOk(chain, corps(3, null, List.of(), List.of())); // v4

        JsonNode page = lireOk(versions(chain));
        List<Long> numeros = new ArrayList<>();
        page.get("items").forEach(i -> numeros.add(i.get("numero").asLong()));
        assertThat(numeros).containsExactly(4L, 1L);
        assertThat(page.get("currentVersion").asLong()).isEqualTo(4);

        // version courante sans instantané : aucune version n'est « courante »
        bumpHerite(chain);
        JsonNode apres = lireOk(versions(chain));
        assertThat(apres.get("currentVersion").asLong()).isEqualTo(5);
        apres.get("items").forEach(i -> assertThat(i.get("current").asBoolean()).isFalse());
    }
}
