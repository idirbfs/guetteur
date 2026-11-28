package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sécurité activée : API d'administration des profils et des utilisateurs, /api/me, configuration publique. */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test",
        "scheduler.security.issuer-uri=https://kc.test/realms/infra", "scheduler.security.client-id=app0000-ui",
        "scheduler.security.console-utilisateurs-url=https://kc.test/console"})
class AdministrationTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext contexte;
    @Autowired AuditLogRepository audit;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environnements;

    private DroitsDeTest droits;
    private RequestPostProcessor admin;

    @BeforeEach
    void init() {
        droits = new DroitsDeTest(contexte);
        droits.administrateur("chef-test");
        admin = DroitsDeTest.jeton("chef-test");
    }

    private JsonNode lire(org.springframework.test.web.servlet.ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString());
    }

    private JsonNode creerProfil(String code) throws Exception {
        return lire(mvc.perform(post("/api/v1/admin/profils").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("code", code, "libelle", "Libellé " + code, "description", "d"))))
                .andExpect(status().isCreated()));
    }

    private void droitsDuProfil(long id, String... codes) throws Exception {
        mvc.perform(put("/api/v1/admin/profils/" + id + "/droits").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("droits", List.of(codes))))).andExpect(status().isOk());
    }

    private long idUtilisateur(String identifiant) throws Exception {
        JsonNode liste = lire(mvc.perform(get("/api/v1/admin/utilisateurs").with(admin)).andExpect(status().isOk()));
        for (JsonNode u : liste) {
            if (identifiant.equals(u.get("identifiant").asText())) {
                return u.get("id").asLong();
            }
        }
        throw new AssertionError("utilisateur absent : " + identifiant);
    }

    @Test
    void configPublique() throws Exception {
        for (String route : List.of("/api/v1/config/securite")) {
            mvc.perform(get(route)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.enabled").value(true))
                    .andExpect(jsonPath("$.issuer").value("https://kc.test/realms/infra"))
                    .andExpect(jsonPath("$.clientId").value("app0000-ui"));
        }
    }

    @Test
    void meListeLesDroits() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("me-user", "GLOBAL:AGENT:WRITE");
        mvc.perform(get("/api/v1/me").with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.identifiant").value("me-user"))
                .andExpect(jsonPath("$.profils[0]").value("T-me-user"))
                .andExpect(jsonPath("$.droits[?(@ == 'GLOBAL:AGENT:WRITE')]").exists())
                .andExpect(jsonPath("$.droits[?(@ == 'GLOBAL:AGENT:READ')]").exists())
                .andExpect(jsonPath("$.consoleUtilisateursUrl").value("https://kc.test/console"));
        mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void catalogueDesDroits() throws Exception {
        for (String code : List.of("CATB", "CATA")) {
            if (environnements.findByCode(code).isEmpty()) {
                droits.cataloguer(environnements.save(new com.homelab.app.domain.Environment(code)));
            }
        }
        JsonNode groupes = lire(mvc.perform(get("/api/v1/admin/droits").with(admin)).andExpect(status().isOk()));
        List<String> portees = new ArrayList<>();
        groupes.forEach(g -> portees.add(g.get("portee").asText()));
        assertThat(portees.get(0)).isEqualTo("GLOBAL");
        assertThat(portees).contains("ENV:CATA", "ENV:CATB").doesNotHaveDuplicates().doesNotContain("CDFIN");
        // plus de portée d'ancien regroupement : seulement GLOBAL, ENV: et APP:
        assertThat(portees.subList(1, portees.size())).allMatch(p -> p.startsWith("ENV:") || p.startsWith("APP:"));
        assertThat(portees.subList(1, portees.size())).isSorted();
        for (JsonNode g : groupes) {
            String portee = g.get("portee").asText();
            assertThat(g.get("droits")).isNotEmpty();
            for (JsonNode d : g.get("droits")) {
                assertThat(d.get("code").asText()).startsWith(portee + ":");
                assertThat(d.has("type") && d.has("action") && d.has("libelle")).isTrue();
            }
        }
    }

    @Test
    void lectureSeuleNePeutPasEcrire() throws Exception {
        RequestPostProcessor lecteur = droits.utilisateur("lecteur-adm", "GLOBAL:ADMINISTRATION:READ");
        mvc.perform(get("/api/v1/admin/profils").with(lecteur)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/admin/profils").with(lecteur).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"NOPE\",\"libelle\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : GLOBAL:ADMINISTRATION:WRITE"));
    }

    @Test
    void profilPersonnaliseAppliqueSansReconnexion() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("simple", "GLOBAL:AGENT:READ");
        mvc.perform(get("/api/v1/admin/profils").with(jeton)).andExpect(status().isForbidden());

        long profil = creerProfil("LECT-ADMIN").get("id").asLong();
        droitsDuProfil(profil, "GLOBAL:ADMINISTRATION:READ");
        long utilisateur = idUtilisateur("simple");
        mvc.perform(put("/api/v1/admin/utilisateurs/" + utilisateur + "/profils").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("profils", List.of("T-simple", "LECT-ADMIN")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profils.length()").value(2));

        mvc.perform(get("/api/v1/admin/profils").with(jeton)).andExpect(status().isOk());
    }

    @Test
    void droitsAvecImplicationsEtCodesInconnus() throws Exception {
        long profil = creerProfil("IMPL").get("id").asLong();
        JsonNode vue = lire(mvc.perform(put("/api/v1/admin/profils/" + profil + "/droits").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"droits\":[\"GLOBAL:AGENT:WRITE\"]}")).andExpect(status().isOk()));
        List<String> codes = new ArrayList<>();
        vue.get("droits").forEach(d -> codes.add(d.asText()));
        assertThat(codes).containsExactlyInAnyOrder("GLOBAL:AGENT:WRITE", "GLOBAL:AGENT:READ");

        mvc.perform(put("/api/v1/admin/profils/" + profil + "/droits").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"droits\":[\"GLOBAL:AGENT:WRITE\",\"BIDON:JOB:WRITE\",\"n'importe quoi\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(2))
                .andExpect(jsonPath("$.problems[0].field").value("droits"));
    }

    @Test
    void profilSystemeNonModifiable409() throws Exception {
        JsonNode liste = lire(mvc.perform(get("/api/v1/admin/profils").with(admin)).andExpect(status().isOk()));
        long id = -1;
        for (JsonNode p : liste) {
            if ("ADMIN".equals(p.get("code").asText())) {
                assertThat(p.get("systeme").asBoolean()).isTrue();
                id = p.get("id").asLong();
            }
        }
        mvc.perform(put("/api/v1/admin/profils/" + id + "/droits").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"droits\":[]}")).andExpect(status().isConflict());
        mvc.perform(put("/api/v1/admin/profils/" + id).with(admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"libelle\":\"x\"}")).andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/admin/profils/" + id).with(admin)).andExpect(status().isConflict());
    }

    @Test
    void adminInitialNonRetirable409() throws Exception {
        long id = idUtilisateur("chef-test");
        mvc.perform(put("/api/v1/admin/utilisateurs/" + id + "/profils").with(admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"profils\":[]}"))
                .andExpect(status().isConflict());
        JsonNode liste = lire(mvc.perform(get("/api/v1/admin/utilisateurs").with(admin)));
        for (JsonNode u : liste) {
            if ("chef-test".equals(u.get("identifiant").asText())) {
                assertThat(u.get("adminInitial").asBoolean()).isTrue();
            }
        }
    }

    @Test
    void dupliquerProfil() throws Exception {
        long source = creerProfil("SRC").get("id").asLong();
        droitsDuProfil(source, "GLOBAL:AGENT:WRITE", "GLOBAL:ENVIRONNEMENT:READ");
        JsonNode copie = lire(mvc.perform(post("/api/v1/admin/profils/" + source + "/dupliquer").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"COPIE\",\"libelle\":\"Copie\"}")).andExpect(status().isCreated()));
        assertThat(copie.get("code").asText()).isEqualTo("COPIE");
        assertThat(copie.get("systeme").asBoolean()).isFalse();
        assertThat(copie.get("droits")).hasSize(3);
        // code déjà pris
        mvc.perform(post("/api/v1/admin/profils/" + source + "/dupliquer").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"COPIE\",\"libelle\":\"Copie\"}"))
                .andExpect(status().isConflict());
        // la copie d'un profil système est un profil ordinaire
        long idAdmin = -1;
        for (JsonNode p : lire(mvc.perform(get("/api/v1/admin/profils").with(admin)))) {
            if ("ADMIN".equals(p.get("code").asText())) idAdmin = p.get("id").asLong();
        }
        JsonNode copieAdmin = lire(mvc.perform(post("/api/v1/admin/profils/" + idAdmin + "/dupliquer").with(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ADMIN2\",\"libelle\":\"Admin bis\"}")).andExpect(status().isCreated()));
        assertThat(copieAdmin.get("systeme").asBoolean()).isFalse();
        droitsDuProfil(copieAdmin.get("id").asLong(), "GLOBAL:AGENT:READ");
    }

    @Test
    void suppressionEtModificationDunProfil() throws Exception {
        long id = creerProfil("A-SUPPRIMER").get("id").asLong();
        mvc.perform(put("/api/v1/admin/profils/" + id).with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"libelle\":\"Nouveau\",\"description\":\"nd\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.libelle").value("Nouveau"));
        mvc.perform(get("/api/v1/admin/profils/" + id).with(admin)).andExpect(status().isOk());
        mvc.perform(delete("/api/v1/admin/profils/" + id).with(admin)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/admin/profils/" + id).with(admin)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/admin/profils").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"ADMIN\",\"libelle\":\"doublon\"}")).andExpect(status().isConflict());
        mvc.perform(post("/api/v1/admin/profils").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"mauvais code\",\"libelle\":\"x\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void auditDesChangements() throws Exception {
        long id = creerProfil("AUDITE").get("id").asLong();
        droitsDuProfil(id, "GLOBAL:AGENT:WRITE");
        droitsDuProfil(id, "GLOBAL:ENVIRONNEMENT:READ");
        droits.utilisateur("cible-audit", "GLOBAL:AGENT:READ");
        long utilisateur = idUtilisateur("cible-audit");
        mvc.perform(put("/api/v1/admin/utilisateurs/" + utilisateur + "/profils").with(admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"profils\":[\"AUDITE\"]}")).andExpect(status().isOk());

        List<AuditLog> profil = audit.findAll().stream().filter(a -> ("profil " + id).equals(a.getTarget())).toList();
        assertThat(profil).extracting(AuditLog::getAction).contains("PROFIL_CREATE", "PROFIL_DROITS");
        AuditLog dernier = profil.stream().filter(a -> "PROFIL_DROITS".equals(a.getAction()))
                .reduce((x, y) -> y).orElseThrow();
        assertThat(dernier.getWho()).isEqualTo("chef-test");
        assertThat(dernier.getDetails()).contains("GLOBAL:ENVIRONNEMENT:READ").contains("GLOBAL:AGENT:WRITE")
                .contains("GLOBAL:AGENT:READ");
        AuditLog u = audit.findAll().stream().filter(a -> ("utilisateur " + utilisateur).equals(a.getTarget()))
                .findFirst().orElseThrow();
        assertThat(u.getAction()).isEqualTo("UTILISATEUR_PROFILS");
        assertThat(u.getDetails()).contains("AUDITE").contains("T-cible-audit");
    }
}
