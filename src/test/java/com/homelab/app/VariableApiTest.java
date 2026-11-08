package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.scheduler.VariableService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API et résolution des variables par application et par chaîne. */
@SpringBootTest
@AutoConfigureMockMvc
class VariableApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mockMvc;
    @Autowired VariableService variableService;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;

    private long applicationId;
    private long chainId;

    private void creerApplicationEtChaine() throws Exception {
        int n = SEQ.incrementAndGet();
        applicationId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content(json(Map.of("code", "VAR" + n, "name", "Variables " + n)))).andReturn());
        chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", applicationId, "name", "chaine-var-" + n)))).andReturn());
    }

    private MvcResult creer(String scope, long scopeId, String name, String value, boolean secret) throws Exception {
        return mockMvc.perform(post("/api/v1/variables").contentType("application/json")
                .content(json(Map.of("scope", scope, "scopeId", scopeId, "name", name,
                        "value", value, "secret", secret)))).andReturn();
    }

    private Run nouveauRun(LocalDate date) {
        Chain chain = chainRepository.findById(chainId).orElseThrow();
        Production production = new Production();
        production.setChain(chain);
        production.setDateProduction(date);
        production = productionRepository.save(production);
        Job job = new Job();
        job.setApplication(chain.getApplication());
        job.setName("job-var-" + SEQ.incrementAndGet());
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        Run run = new Run();
        run.setProduction(production);
        run.setJob(job);
        return runRepository.save(run);
    }

    @Test
    void nomInvalideRefuse() throws Exception {
        creerApplicationEtChaine();
        for (String nom : new String[]{"PATH", "HOME", "IFS", "USER", "SHELL", "PWD", "LD_PRELOAD",
                "LD_LIBRARY_PATH", "DATE_PRODUCTION", "CHAINE", "RUN_ID", "2X", "a-b", "minuscule", ""}) {
            assertThat(creer("APPLICATION", applicationId, nom, "v", false).getResponse().getStatus())
                    .as("nom %s", nom).isEqualTo(400);
        }
        assertThat(creer("APPLICATION", applicationId, "MA_VAR_1", "v", false).getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    void doublonRefuse() throws Exception {
        creerApplicationEtChaine();
        assertThat(creer("CHAIN", chainId, "DOUBLON", "a", false).getResponse().getStatus()).isEqualTo(200);
        assertThat(creer("CHAIN", chainId, "DOUBLON", "b", false).getResponse().getStatus()).isEqualTo(409);
        // même nom dans une autre portée : autorisé
        assertThat(creer("APPLICATION", applicationId, "DOUBLON", "c", false).getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    void porteeInconnueRefusee() throws Exception {
        creerApplicationEtChaine();
        assertThat(creer("CHAIN", 987654L, "X", "v", false).getResponse().getStatus()).isEqualTo(404);
        assertThat(creer("GLOBAL", 1L, "X", "v", false).getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void chainePrimeSurApplication() throws Exception {
        creerApplicationEtChaine();
        creer("APPLICATION", applicationId, "ENVIRONNEMENT", "app", false);
        creer("APPLICATION", applicationId, "SEULEMENT_APP", "a", false);
        creer("CHAIN", chainId, "ENVIRONNEMENT", "chaine", false);

        Map<String, String> vars = variableService.resolve(nouveauRun(LocalDate.of(2026, 3, 9)));
        assertThat(vars).containsEntry("ENVIRONNEMENT", "chaine").containsEntry("SEULEMENT_APP", "a");
    }

    @Test
    void resolveFournitLesPredefinies() throws Exception {
        creerApplicationEtChaine();
        Run run = nouveauRun(LocalDate.of(2026, 3, 9));
        Map<String, String> vars = variableService.resolve(run);
        assertThat(vars).containsEntry("DATE_PRODUCTION", "2026-03-09")
                .containsEntry("CHAINE", run.getProduction().getChain().getName())
                .containsEntry("RUN_ID", String.valueOf(run.getId()));
    }

    @Test
    void secretMasqueEnLecture() throws Exception {
        creerApplicationEtChaine();
        MvcResult cree = creer("APPLICATION", applicationId, "MOT_DE_PASSE", "s3cr3t", true);
        assertThat(cree.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("s3cr3t");
        long id = id(cree);
        creer("APPLICATION", applicationId, "PUBLIC", "visible", false);

        MvcResult liste = mockMvc.perform(get("/api/v1/variables?scope=APPLICATION&scopeId=" + applicationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andReturn();
        String corps = liste.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(corps).doesNotContain("s3cr3t").contains("***").contains("visible");
        mockMvc.perform(get("/api/v1/variables/" + id)).andExpect(jsonPath("$.value").value("***"));

        // une mise à jour qui renvoie "***" conserve la valeur réelle
        MvcResult maj = mockMvc.perform(put("/api/v1/variables/" + id).contentType("application/json")
                .content(json(Map.of("scope", "APPLICATION", "scopeId", applicationId, "name", "MOT_DE_PASSE",
                        "value", "***", "secret", true)))).andExpect(status().isOk()).andReturn();
        assertThat(maj.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("s3cr3t");
        Run run = nouveauRun(LocalDate.of(2026, 3, 9));
        assertThat(variableService.secretValues(run)).containsExactly("s3cr3t");
        assertThat(variableService.resolve(run)).containsEntry("MOT_DE_PASSE", "s3cr3t");

        // une vraie nouvelle valeur remplace l'ancienne
        mockMvc.perform(put("/api/v1/variables/" + id).contentType("application/json")
                .content(json(Map.of("scope", "APPLICATION", "scopeId", applicationId, "name", "MOT_DE_PASSE",
                        "value", "nouveau", "secret", true)))).andExpect(status().isOk());
        assertThat(variableService.secretValues(run)).containsExactly("nouveau");

        mockMvc.perform(delete("/api/v1/variables/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/variables/" + id)).andExpect(status().isNotFound());
    }

    private MvcResult maj(long id, String scope, long scopeId, String nom, String valeur, boolean secret) throws Exception {
        return mockMvc.perform(put("/api/v1/variables/" + id).contentType("application/json")
                .content(json(Map.of("scope", scope, "scopeId", scopeId, "name", nom,
                        "value", valeur, "secret", secret)))).andReturn();
    }

    @Test
    void retirerLeSecretSansNouvelleValeurRefuse() throws Exception {
        creerApplicationEtChaine();
        long id = id(creer("APPLICATION", applicationId, "JETON", "s3cr3t", true));
        MvcResult r = maj(id, "APPLICATION", applicationId, "JETON", "***", false);
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("fournir la nouvelle valeur pour retirer le secret");
        Run run = nouveauRun(LocalDate.of(2026, 3, 9));
        assertThat(variableService.resolve(run)).containsEntry("JETON", "s3cr3t");
        assertThat(variableService.secretValues(run)).containsExactly("s3cr3t");
    }

    @Test
    void retirerLeSecretAvecNouvelleValeurFonctionne() throws Exception {
        creerApplicationEtChaine();
        long id = id(creer("APPLICATION", applicationId, "JETON", "s3cr3t", true));
        assertThat(maj(id, "APPLICATION", applicationId, "JETON", "clair", false).getResponse().getStatus())
                .isEqualTo(200);
        mockMvc.perform(get("/api/v1/variables/" + id))
                .andExpect(jsonPath("$.value").value("clair")).andExpect(jsonPath("$.secret").value(false));
    }

    @Test
    void supprimerUneChaineSupprimeSesVariables() throws Exception {
        creerApplicationEtChaine();
        creer("CHAIN", chainId, "LOCALE", "v", true);
        mockMvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chainId)).isEmpty();
    }

    @Test
    void supprimerUneApplicationSupprimeSesVariablesEtCellesDeSesChaines() throws Exception {
        // une application qui a encore une chaîne ne peut pas être supprimée (clé étrangère) :
        // on supprime d'abord la chaîne, puis l'application vide
        creerApplicationEtChaine();
        creer("APPLICATION", applicationId, "GLOBALE", "v", false);
        creer("CHAIN", chainId, "LOCALE", "v", false);
        mockMvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/applications/" + applicationId)).andExpect(status().isOk());
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.APPLICATION, applicationId))
                .isEmpty();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chainId)).isEmpty();
    }

    @Test
    void secretValuesExclutUnSecretMasqueParUneVariableDeChaineNonSecrete() throws Exception {
        creerApplicationEtChaine();
        creer("APPLICATION", applicationId, "JETON", "secret-app", true);
        creer("CHAIN", chainId, "JETON", "clair-chaine", false);
        Run run = nouveauRun(LocalDate.of(2026, 3, 9));
        assertThat(variableService.resolve(run)).containsEntry("JETON", "clair-chaine");
        assertThat(variableService.secretValues(run)).isEmpty();
    }

    private static long id(MvcResult r) throws Exception {
        return MAPPER.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();
    }

    private static String json(Object o) throws Exception {
        return MAPPER.writeValueAsString(o);
    }
}
