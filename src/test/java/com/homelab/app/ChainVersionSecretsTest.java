package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Aucune valeur sensible ne sort jamais des routes de lecture : ni valeur de variable secrète, ni URL de
 * webhook, ni libellé d'audit qui les reprendrait. Un faux secret est injecté partout où il pourrait fuir.
 */
class ChainVersionSecretsTest extends AbstractVersionsTest {

    private static final String SECRET = "S3CR3T-VALEUR-0001";
    private static final String SECRET2 = "S3CR3T-VALEUR-0002";
    private static final String WEBHOOK = "https://hooks.exemple/WEBHOOK-JETON-0001";
    private static final String WEBHOOK2 = "https://hooks.exemple/WEBHOOK-JETON-0002";

    @Test
    void aucuneValeurSensibleDansLesReponsesDeLecture() throws Exception {
        Environment app = application("VS-FUITE");
        Job job = job(app, "appel", "echo ok", 60);
        Chain chain = chaine(app, "fuite");

        // v1 : variable secrète, webhook, variable publique
        Map<String, Object> v1 = corps(0, "v1", List.of(etape("a", null, "A", jobParId(job))), List.of());
        v1.put("variables", List.of(variableVoulue(null, "TOKEN", SECRET, true),
                variableVoulue(null, "REGION", "eu", false)));
        v1.put("alertRule", alerte(true, false, "2.0", WEBHOOK));
        publierOk(chain, v1);
        ChainStep a = etapesActives(chain).get(0);
        Variable token = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().filter(v -> v.getName().equals("TOKEN")).findFirst().orElseThrow();
        Variable region = variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .stream().filter(v -> v.getName().equals("REGION")).findFirst().orElseThrow();

        // v2 : la valeur du secret et le webhook changent (détectés par l'audit sans être écrits)
        Map<String, Object> v2 = corps(1, "v2", List.of(etape("a", a.getId(), "A", jobParId(job))), List.of());
        v2.put("variables", List.of(variableVoulue(token.getId(), "TOKEN", SECRET2, true),
                variableVoulue(region.getId(), "REGION", "us", false)));
        v2.put("alertRule", alerte(true, true, "2.0", WEBHOOK2));
        publierOk(chain, v2);

        String liste = lire(versions(chain)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String v1Lue = lire(versions(chain) + "/1").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String v2Lue = lire(versions(chain) + "/2").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String compare = lire(versions(chain) + "/compare?from=1&to=2").andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString();

        for (String corps : List.of(liste, v1Lue, v2Lue, compare)) {
            assertThat(corps).doesNotContain(SECRET).doesNotContain(SECRET2)
                    .doesNotContain(WEBHOOK).doesNotContain(WEBHOOK2)
                    .doesNotContain("hooks.exemple").doesNotContain("WEBHOOK-JETON");
        }
        // ce qui reste lisible : nom et drapeau du secret, drapeau du webhook, valeur de la variable publique
        JsonNode inst = arbre(v2Lue).get("snapshot");
        assertThat(inst.at("/variables/0/name").asText()).isEqualTo("REGION");
        assertThat(inst.at("/variables/0/value").asText()).isEqualTo("us");
        assertThat(inst.at("/variables/1/name").asText()).isEqualTo("TOKEN");
        assertThat(inst.at("/variables/1/secret").asBoolean()).isTrue();
        assertThat(inst.at("/variables/1").has("value")).isFalse();
        assertThat(inst.at("/alertRule/webhookConfigured").asBoolean()).isTrue();
        // le changement du secret et du webhook est tracé par l'audit sans valeur
        assertThat(textes(arbre(v2Lue).get("changes"))).contains("variable modifiée : REGION (valeur eu → us)");
        assertThat(v2Lue).contains("valeur modifiée").contains("webhookUrl modifiée");
    }

    @Test
    void lePayloadNEstPasUnSecretMaisSeulLOperateurLeVoit() throws Exception {
        // sécurité désactivée (mode ouvert) : tout le monde est opérateur, le payload est rendu
        Environment app = application("VS-PAYLOAD");
        Job job = job(app, "appel", "curl -H 'Authorization: Bearer PAYLOAD-SENSIBLE' https://x", 60);
        Chain chain = chaine(app, "payload");
        publierABC(chain, job);

        JsonNode v1 = lireOk(versions(chain) + "/1");

        assertThat(v1.get("payloadsMasked").asBoolean()).isFalse();
        assertThat(v1.at("/snapshot/jobs/0/taskPayload").asText()).contains("PAYLOAD-SENSIBLE");
    }
}
