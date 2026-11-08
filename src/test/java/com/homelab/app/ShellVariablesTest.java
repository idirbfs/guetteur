package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Jobs SHELL : les variables arrivent en variables d'environnement (jamais par substitution dans
 * le texte de la commande) et les valeurs secrètes sont masquées dans la sortie conservée.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ShellVariablesTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mockMvc;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    @Test
    void shellRecoitLesVariablesEnEnvironnement() throws Exception {
        Run run = executer("echo \"valeur=$MA_VAR chaine=$CHAINE\"; echo '{{MA_VAR}}'",
                Map.of("MA_VAR", "bonjour le monde"), Map.of());

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(run.getDetails()).contains("valeur=bonjour le monde chaine=chaine-shellvar-");
        // le texte de la commande n'est jamais rendu : {{MA_VAR}} reste littéral pour le shell
        assertThat(run.getDetails()).contains("{{MA_VAR}}");
    }

    @Test
    void secretJamaisDansLaSortie() throws Exception {
        Run ok = executer("echo \"jeton=$JETON\"; echo \"$JETON\" >&2",
                Map.of(), Map.of("JETON", "s3cr3t-tres-long"));
        assertThat(ok.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(ok.getDetails()).contains("jeton=***").doesNotContain("s3cr3t-tres-long");

        Run ko = executer("echo \"erreur avec $JETON\" >&2; exit 3",
                Map.of(), Map.of("JETON", "s3cr3t-tres-long"));
        assertThat(ko.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(ko.getExitCode()).isEqualTo(3);
        assertThat(ko.getDetails()).contains("erreur avec ***").doesNotContain("s3cr3t-tres-long");
    }

    @Test
    void secretCoupeALaLimiteEstQuandMemeMasque() throws Exception {
        String secret = "SECRET-CHEVAUCHANT-0123456789";
        // 23 990 caractères de remplissage : le secret commence 10 caractères avant la limite de
        // 24 000 conservés et se termine après
        Run run = executer("printf '%23990s' '' | tr ' ' x; printf '%s' \"$JETON\"",
                Map.of(), Map.of("JETON", secret));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertAucunMorceauDuSecret(run.getDetails(), secret);
        assertThat(run.getDetails()).startsWith("xxxx").contains("***");
    }

    @Test
    void secretRepeteAuDelaDeLaLimiteNeLaissePasDePrefixe() throws Exception {
        String secret = "JETON-REPETE-ABCDEFGHIJ"; // 23 caractères
        // 1 100 exemplaires = 25 300 caractères : la lecture déborde (capacité 24 000 + 22) et le
        // dernier exemplaire conservé est coupé ; les « *** » qui précèdent raccourcissent le texte
        Run run = executer("i=0; while [ $i -lt 1100 ]; do printf '%s' \"$JETON\"; i=$((i+1)); done",
                Map.of(), Map.of("JETON", secret));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(run.getDetails()).startsWith("***");
        assertAucunMorceauDuSecret(run.getDetails(), secret);
    }

    @Test
    void secretsImbriquesCoupesALaLimiteNeLaissentPasDeReste() throws Exception {
        String url = "postgres://u:pw123@h/db"; // 23 caractères, contient le secret « pw123 »
        // 10 URL (230 car., masquées en 30) + 23 774 « x » + URL : la capacité (24 000 + 22) coupe
        // la dernière URL juste après « pw123 » ; les masquages précédents ramènent la fin sous 24 000
        Run run = executer("i=0; while [ $i -lt 10 ]; do printf '%s' \"$URL_DB\"; i=$((i+1)); done; "
                        + "printf '%23774s' '' | tr ' ' x; printf '%s%s' \"$URL_DB\" \"$URL_DB\"",
                Map.of(), Map.of("URL_DB", url, "MDP", "pw123"));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(run.getDetails()).startsWith("******").doesNotContain("postgres").doesNotContain("u:***");
        assertAucunMorceauDuSecret(run.getDetails(), url);
        assertAucunMorceauDuSecret(run.getDetails(), "pw123");
    }

    @Test
    void sortieCompleteSansDebordementResteIntacte() throws Exception {
        // sortie complète (pas de débordement) : une fin qui ressemble au début du secret est conservée
        Run run = executer("printf 'debut %s fin JETON-COM' \"$JETON\"",
                Map.of(), Map.of("JETON", "JETON-COMPLET-XYZ"));

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(run.getDetails()).isEqualTo("debut *** fin JETON-COM");
    }

    /** Ni le secret entier, ni un préfixe de plus de 2 caractères laissé en fin de texte (troncature). */
    static void assertAucunMorceauDuSecret(String stocke, String secret) {
        assertThat(stocke).doesNotContain(secret);
        for (int k = 3; k < secret.length(); k++) {
            assertThat(stocke).as("préfixe de %d caractères du secret visible en fin de texte", k)
                    .doesNotEndWith(secret.substring(0, k));
        }
    }

    @Test
    void scriptAvecDollarAccoladesInchange() throws Exception {
        Run run = executer("A=locale; echo \"a=${A} v=${MA_VAR} h=${HOME:+defini}\"",
                Map.of("MA_VAR", "x"), Map.of());

        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(run.getDetails()).contains("a=locale v=x h=defini");
    }

    /** Crée application, variables (secrètes ou non, portée application), job, chaîne, et exécute. */
    private Run executer(String script, Map<String, String> vars, Map<String, String> secrets) throws Exception {
        int n = SEQ.incrementAndGet();
        long appId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content(json(Map.of("code", "SHELLVAR" + n, "name", "Shell var " + n))))
                .andExpect(status().isOk()).andReturn());
        for (Map.Entry<String, String> v : vars.entrySet()) {
            creerVariable(appId, v.getKey(), v.getValue(), false);
        }
        for (Map.Entry<String, String> v : secrets.entrySet()) {
            creerVariable(appId, v.getKey(), v.getValue(), true);
        }
        long jobId = id(mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "shellvar-" + n, "type", "SHELL",
                        "taskPayload", script, "timeoutSeconds", 20, "retryCount", 0))))
                .andExpect(status().isOk()).andReturn());
        long chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "chaine-shellvar-" + n))))
                .andExpect(status().isOk()).andReturn());
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps").contentType("application/json")
                .content(json(Map.of("jobId", jobId, "name", "etape", "orderHint", 1))))
                .andExpect(status().isOk());
        long triggerId = id(mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content(json(Map.of("targetId", chainId, "scheduleType", "MANUAL", "productionDateOffset", 0))))
                .andExpect(status().isOk()).andReturn());
        long productionId = id(mockMvc.perform(post("/api/v1/triggers/" + triggerId + "/fire"))
                .andExpect(status().isOk()).andReturn());

        for (int i = 0; i < 40; i++) {
            runScheduler.advance();
            Production prod = productionRepository.findById(productionId).orElseThrow();
            if (prod.getStatus() == ProductionStatus.DONE_OK || prod.getStatus() == ProductionStatus.DONE_KO) {
                break;
            }
            Thread.sleep(250);
        }
        List<Run> runs = runRepository.findByProductionId(productionId);
        assertThat(runs).hasSize(1);
        return runs.get(0);
    }

    private void creerVariable(long appId, String name, String value, boolean secret) throws Exception {
        mockMvc.perform(post("/api/v1/variables").contentType("application/json")
                .content(json(Map.of("scope", "APPLICATION", "scopeId", appId, "name", name,
                        "value", value, "secret", secret))))
                .andExpect(status().isOk());
    }

    private static String json(Object o) throws Exception {
        return MAPPER.writeValueAsString(o);
    }

    private static long id(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();
    }
}
