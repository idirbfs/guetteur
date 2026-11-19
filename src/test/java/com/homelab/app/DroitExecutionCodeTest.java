package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.ProfilRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sécurité activée : écrire un job qui exécute du code (SHELL, SSH, SQL_SCRIPT, AGENT, K8S_JOB) exige JOB:EXECUTE_CODE en plus
 * de JOB:WRITE, au catalogue de jobs comme dans la publication de conception.
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class DroitExecutionCodeTest extends SubChainTestBase {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ProfilRepository profils;
    @Autowired CatalogueDroits catalogue;
    @Autowired TransactionTemplate tx;

    private RequestPostProcessor utilisateur(String sujet, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(sujet, codes);
    }

    private ResultActions creerJob(RequestPostProcessor jeton, Chain c, JobType type, String payload) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("applicationId", c.getApplication().getId());
        corps.put("chainId", c.getId());
        corps.put("name", "j-" + type + "-" + System.nanoTime());
        corps.put("type", type.name());
        corps.put("taskPayload", payload);
        return mvc.perform(post("/api/v1/jobs").with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    private ResultActions modifierJob(RequestPostProcessor jeton, Job j, JobType type, String payload) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("applicationId", j.getApplication().getId());
        corps.put("name", j.getName());
        corps.put("type", type.name());
        corps.put("taskPayload", payload);
        return mvc.perform(put("/api/v1/jobs/" + j.getId()).with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    @Test
    void creerUnJobShellExigeLeDroitDeCode() throws Exception {
        Chain a = chain(app("XC-A"), "c");
        RequestPostProcessor sansCode = utilisateur("xc-sans", "APP:" + a.getId() + ":JOB:WRITE");
        RequestPostProcessor avecCode = utilisateur("xc-avec", "APP:" + a.getId() + ":JOB:WRITE", "APP:" + a.getId() + ":JOB:EXECUTE_CODE");

        creerJob(sansCode, a, JobType.SHELL, "id").andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + a.getId() + ":JOB:EXECUTE_CODE")));
        creerJob(sansCode, a, JobType.SQL_SCRIPT, "{}").andExpect(status().isForbidden());
        creerJob(sansCode, a, JobType.SSH, "{}").andExpect(status().isForbidden());
        // un job qui n'exécute pas de code reste permis avec JOB:WRITE seul
        creerJob(sansCode, a, JobType.HTTP, "http://192.168.1.1/").andExpect(status().isOk());
        creerJob(avecCode, a, JobType.SHELL, "id").andExpect(status().isOk());
    }

    @Test
    void lePremierDroitSeulNeSuffitPas() throws Exception {
        Chain a = chain(app("XC-B"), "c");
        creerJob(utilisateur("xc-seul", "APP:" + a.getId() + ":JOB:EXECUTE_CODE"), a, JobType.SHELL, "id").andExpect(status().isForbidden());
    }

    @Test
    void modifierOuTransformerUnJobDeCodeExigeLeDroit() throws Exception {
        Application a = app("XC-C");
        Chain c = chain(a, "c");
        Job shell = etape(c, "s", JobType.SHELL, "echo 1", 0, 60).getJob();
        Job http = etape(c, "h", JobType.HTTP, "http://192.168.1.1/", 0, 60).getJob();
        RequestPostProcessor sansCode = utilisateur("xc-mod", "XC-C:JOB:WRITE");
        RequestPostProcessor avecCode = utilisateur("xc-mod2", "XC-C:JOB:WRITE", "XC-C:JOB:EXECUTE_CODE");

        modifierJob(sansCode, shell, JobType.SHELL, "curl evil").andExpect(status().isForbidden());
        modifierJob(sansCode, http, JobType.SHELL, "curl evil").andExpect(status().isForbidden());
        modifierJob(sansCode, http, JobType.HTTP, "http://192.168.1.2/").andExpect(status().isOk());
        modifierJob(avecCode, shell, JobType.SHELL, "echo 2").andExpect(status().isOk());
        assertThat(jobRepository.findById(shell.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo 2");
        assertThat(jobRepository.findById(http.getId()).orElseThrow().getType()).isEqualTo(JobType.HTTP);
    }

    private ResultActions publier(RequestPostProcessor jeton, Chain c, Map<String, Object> etape) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + c.getId() + "/design").with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", chainRepository.currentVersion(c.getId()),
                        "steps", List.of(etape), "dependencies", List.of()))));
    }

    private Map<String, Object> etapeNeuve(Application a, JobType type, String payload) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", a.getId());
        champs.put("name", "nouveau-" + type);
        champs.put("type", type.name());
        champs.put("taskPayload", payload);
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "n");
        etape.put("name", "nouveau");
        etape.put("job", Map.of("fields", champs));
        return etape;
    }

    @Test
    void publierUnNouveauJobShellDansLEditeurExigeLeDroit() throws Exception {
        Application a = app("XC-D");
        Chain c = chain(a, "c");
        long avant = chainRepository.currentVersion(c.getId());
        String[] base = {"XC-D:CHAINE:WRITE", "XC-D:MEP:EXECUTE", "XC-D:JOB:WRITE"};
        RequestPostProcessor sansCode = utilisateur("xc-ed1", base);
        RequestPostProcessor avecCode = utilisateur("xc-ed2", "XC-D:CHAINE:WRITE", "XC-D:MEP:EXECUTE", "XC-D:JOB:WRITE",
                "XC-D:JOB:EXECUTE_CODE");

        publier(sansCode, c, etapeNeuve(a, JobType.SHELL, "rm -rf /tmp/x")).andExpect(status().isForbidden())
                .andExpect(content().string(containsString("APP:" + c.getId() + ":JOB:EXECUTE_CODE")));
        assertThat(chainRepository.currentVersion(c.getId())).isEqualTo(avant);
        publier(avecCode, c, etapeNeuve(a, JobType.SHELL, "echo ok")).andExpect(status().isOk());
    }

    @Test
    void publierUnJobHttpNeDemandePasLeDroitDeCode() throws Exception {
        Application a = app("XC-E");
        Chain c = chain(a, "c");
        RequestPostProcessor jeton = utilisateur("xc-ed3", "XC-E:CHAINE:WRITE", "XC-E:MEP:EXECUTE", "XC-E:JOB:WRITE");
        publier(jeton, c, etapeNeuve(a, JobType.HTTP, "http://192.168.1.1/")).andExpect(status().isOk());
    }

    @Test
    void leProfilAdminPorteLeDroitPourLesApplicationsExistantes() {
        Application a = app("XC-F");
        Chain c = chain(a, "c");
        catalogue.chaineCreee(c);
        String code = "APP:" + c.getId() + ":JOB:EXECUTE_CODE";
        boolean porte = tx.execute(s -> profils.findByCode("ADMIN").orElseThrow().getDroits().stream()
                .anyMatch(d -> d.codeDroit().code().equals(code)));
        assertThat(porte).isTrue();
        boolean lectureGlobale = tx.execute(s -> profils.findByCode("LECTURE_GLOBALE").orElseThrow().getDroits().stream()
                .anyMatch(d -> d.codeDroit().code().equals(code)));
        assertThat(lectureGlobale).isFalse();
    }

    @Test
    void uneReferenceDeSecretNePeutPasDesignerUneVariableDeLOrdonnanceur() {
        assertThat(ConnexionService.problemeDeReference("DB", null, "DB_PASSWORD")).contains("ordonnanceur");
        assertThat(ConnexionService.problemeDeReference("SPRING", null, "SPRING_DATASOURCE_PASSWORD")).isNotNull();
        assertThat(ConnexionService.problemeDeReference("SCHEDULER", null, "scheduler-security-x")).isNotNull();
        // une référence Kubernetes « nom/clé » ou celle d'un autre environnement reste régie par la règle de préfixe
        assertThat(ConnexionService.problemeDeReference("FIN", null, "FIN_DB_PWD")).isNull();
        assertThat(ConnexionService.problemeDeReference("FIN", null, "fin-db-prod/pwd")).isNull();
        assertThat(ConnexionService.problemeDeReference("FIN", null, "DB_PASSWORD")).isNotNull();
    }
}
