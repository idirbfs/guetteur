package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.scheduler.ConnexionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #281 : connexions, calendriers et ressources partageables. Propriétaire facultatif, partage par environnement, objet
 * global ; lecture et écriture selon le propriétaire ; résolution par nom (un environnement ne voit que ce qu'il peut utiliser).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class ObjetsPartageablesApiTest {

    private static final String JDBC = "{\\\"url\\\":\\\"jdbc:postgresql://h:5432/b\\\"}";

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired ApplicationContext contexte;
    @Autowired EnvironmentRepository environnements;
    @Autowired ConnexionRepository connexions;
    @Autowired ConnexionService service;

    /** Objets sans propriétaire : visibles de tous les environnements, donc retirés pour ne pas fausser les autres tests. */
    @org.junit.jupiter.api.AfterEach
    void retirerLesObjetsGlobaux() {
        jdbc.update("delete from connexion where environment_id is null");
        jdbc.update("delete from calendar where environment_id is null");
        jdbc.update("delete from ressource where environment_id is null");
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private Environment env(String code) {
        return environnements.save(new Environment(code + System.nanoTime() % 1_000_000_000L));
    }

    private RequestPostProcessor user(String login, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(login + System.nanoTime(), codes);
    }

    private String connexion(Long env, String nom, String secretRef, String partage) {
        return "{" + (env == null ? "" : "\"environmentId\":" + env + ",") + "\"name\":\"" + nom + "\",\"type\":\"JDBC\","
                + (secretRef == null ? "" : "\"secretRef\":\"" + secretRef + "\",") + "\"options\":\"" + JDBC + "\""
                + (partage == null ? "" : ",\"partageAvec\":" + partage) + "}";
    }

    @Test
    void ecritureSelonLeProprietaire() throws Exception {
        Environment a = env("PA");
        RequestPostProcessor ecrivainA = user("ecrivain-a", "ENV:" + a.getCode() + ":CONNEXION:WRITE");
        String nom = "propre" + System.nanoTime();
        // le droit d'environnement suffit pour un objet de l'environnement…
        mvc.perform(post("/api/v1/connexions").with(ecrivainA).contentType("application/json")
                        .content(connexion(a.getId(), nom, null, null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(false))
                .andExpect(jsonPath("$.environmentCode").value(a.getCode()));
        // …mais pas pour un objet global : il faut le droit global
        mvc.perform(post("/api/v1/connexions").with(ecrivainA).contentType("application/json")
                        .content(connexion(null, "glob" + System.nanoTime(), null, null)))
                .andExpect(status().isForbidden());
        String globale = "g" + System.nanoTime();
        mvc.perform(post("/api/v1/connexions").with(user("global", "GLOBAL:CONNEXION:WRITE")).contentType("application/json")
                        .content(connexion(null, globale, globale + "-db/pwd", null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(true))
                .andExpect(jsonPath("$.environmentId").doesNotExist());
    }

    @Test
    void sansProprietaireLePrefixeDuSecretEstLeNomDeLaConnexion() throws Exception {
        RequestPostProcessor global = user("global", "GLOBAL:CONNEXION:WRITE");
        String nom = "pg" + System.nanoTime();
        mvc.perform(post("/api/v1/connexions").with(global).contentType("application/json")
                        .content(connexion(null, nom, "autre-db/pwd", null)))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/connexions").with(global).contentType("application/json")
                        .content(connexion(null, nom, nom + "-db/pwd", null)))
                .andExpect(status().isOk());
    }

    @Test
    void lePartageOuvreLUsageEtLaLecture() throws Exception {
        Environment a = env("SA");
        Environment b = env("SB");
        String nom = "part" + System.nanoTime();
        RequestPostProcessor ecrivainA = user("ecrivain", "ENV:" + a.getCode() + ":CONNEXION:WRITE");
        long id = com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(
                mvc.perform(post("/api/v1/connexions").with(ecrivainA).contentType("application/json")
                                .content(connexion(a.getId(), nom, null, null)))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("id").asLong();
        RequestPostProcessor lecteurB = user("lecteur-b", "ENV:" + b.getCode() + ":CHAINE:READ");

        assertThat(service.utilisable(b.getId(), nom)).isFalse();
        assertThatThrownBy(() -> service.resoudre(b.getId(), nom)).hasMessageContaining("non utilisable");
        mvc.perform(get("/api/v1/connexions/" + id).with(lecteurB)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/connexions").param("environmentId", b.getId().toString()).with(lecteurB))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.name=='" + nom + "')]").isEmpty());

        // l'écrivain de A partage avec B (absent = inchangé : la liste n'est pas touchée par une modification sans elle)
        mvc.perform(put("/api/v1/connexions/" + id).with(ecrivainA).contentType("application/json")
                        .content(connexion(a.getId(), nom, null, "[" + b.getId() + "]")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.partageAvec[0].code").value(b.getCode()));
        mvc.perform(put("/api/v1/connexions/" + id).with(ecrivainA).contentType("application/json")
                        .content(connexion(a.getId(), nom, null, null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.partageAvec.length()").value(1));

        assertThat(service.utilisable(b.getId(), nom)).isTrue();
        assertThat(service.resoudre(b.getId(), nom).getName()).isEqualTo(nom);
        mvc.perform(get("/api/v1/connexions/" + id).with(lecteurB)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/connexions").param("environmentId", b.getId().toString()).with(lecteurB))
                .andExpect(jsonPath("$[?(@.name=='" + nom + "')]").isNotEmpty());
        // lire n'est pas écrire : le lecteur de B ne modifie pas la connexion de A
        mvc.perform(put("/api/v1/connexions/" + id).with(lecteurB).contentType("application/json")
                        .content(connexion(a.getId(), nom, null, null)))
                .andExpect(status().isForbidden());
    }

    @Test
    void unObjetGlobalEstLisiblePourQuiVoitUnEnvironnementEtLeNomEstUniqueEntreEnvironnements() throws Exception {
        Environment a = env("GA");
        Environment b = env("GB");
        String nom = "unique" + System.nanoTime();
        mvc.perform(post("/api/v1/calendars").with(user("global", "GLOBAL:CALENDRIER:WRITE")).contentType("application/json")
                        .content("{\"name\":\"" + nom + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(true));
        mvc.perform(get("/api/v1/calendars").with(user("voit-a", "ENV:" + a.getCode() + ":CHAINE:READ")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.name=='" + nom + "')]").isNotEmpty());
        mvc.perform(get("/api/v1/calendars").with(user("aveugle")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.name=='" + nom + "')]").isEmpty());
        // même nom dans un environnement : refusé (nom unique globalement)
        mvc.perform(post("/api/v1/calendars").with(user("ecrivain-b", "ENV:" + b.getCode() + ":CALENDRIER:WRITE"))
                        .contentType("application/json").content("{\"environmentId\":" + b.getId() + ",\"name\":\"" + nom + "\"}"))
                .andExpect(status().isConflict());
        // ressource : mêmes règles
        mvc.perform(post("/api/v1/ressources").with(user("global", "GLOBAL:RESSOURCE:WRITE")).contentType("application/json")
                        .content("{\"name\":\"" + nom + "\",\"type\":\"MUTEX\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(true));
        mvc.perform(get("/api/v1/ressources").with(user("voit-b", "ENV:" + b.getCode() + ":CHAINE:READ"))
                        .param("environmentId", b.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.name=='" + nom + "')]").isNotEmpty());
    }
}
