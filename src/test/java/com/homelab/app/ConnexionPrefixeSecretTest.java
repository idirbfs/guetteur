package com.homelab.app;

import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.scheduler.ConnexionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Préfixe des secrets : code de l'environnement, ou préfixe hérité de l'ancien regroupement ; environnement obligatoire. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionPrefixeSecretTest {

    /** Le nom d'une connexion est unique globalement (#281) : chaque test repart d'une table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.BeforeEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    @Autowired EnvironmentRepository environnements;
    @Autowired ConnexionRepository connexions;
    @Autowired ConnexionService service;
    @Autowired MockMvc mvc;

    @Test
    void codeDEnvironnementAccepteAutreRefuse() {
        assertThat(ConnexionService.problemeDeReference("PROD", null, "PROD_DB_PWD")).isNull();
        assertThat(ConnexionService.problemeDeReference("PROD", null, "prod-db/pwd")).isNull();
        assertThat(ConnexionService.problemeDeReference("PROD", null, "FIN_DB_PWD")).contains("hors de l'environnement");
        assertThat(ConnexionService.problemeDeReference("PROD", null, "PRODUIT_X")).isNotNull();
    }

    @Test
    void prefixeHeriteAccepteEnPlusDuCodeDEnvironnement() {
        assertThat(ConnexionService.problemeDeReference("PROD", "FIN", "FIN_DB_PWD")).isNull();
        assertThat(ConnexionService.problemeDeReference("PROD", "FIN", "PROD_DB_PWD")).isNull();
        assertThat(ConnexionService.problemeDeReference("PROD", "FIN", "RH_DB_PWD")).isNotNull();
        // le préfixe hérité ne contourne pas l'interdiction des variables de l'ordonnanceur
        assertThat(ConnexionService.problemeDeReference("PROD", "DB", "DB_PASSWORD")).contains("ordonnanceur");
    }

    @Test
    void controleAChaqueRunSelonLePrefixeHerite() {
        Environment env = environnements.save(new Environment("PX" + System.nanoTime() % 1_000_000_000L));
        Connexion c = new Connexion();
        c.setEnvironment(env);
        c.setName("legacy");
        c.setType(ConnexionType.JDBC);
        c.setOptions("{\"url\":\"jdbc:postgresql://h/b\"}");
        c.setSecretRef("ANCIEN_DB_PWD");
        c = connexions.save(c);
        Connexion sansHerite = c;
        assertThatThrownBy(() -> service.verifierPourUsage(sansHerite))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("hors de l'environnement");
        c.setPrefixeSecretHerite("ancien");
        service.verifierPourUsage(c);
        c.setSecretRef(env.getCode() + "_DB_PWD");
        c.setPrefixeSecretHerite(null);
        service.verifierPourUsage(c);
    }

    /** #281 : le propriétaire est facultatif (objet global) ; sans paramètre, les listes renvoient tout. */
    @Test
    void proprietaireFacultatifEtListesSansParametre() throws Exception {
        String nom = "glob" + System.nanoTime();
        mvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content("{\"name\":\"" + nom + "\",\"type\":\"JDBC\",\"options\":\"{\\\"url\\\":\\\"jdbc:postgresql://h/b\\\"}\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(true))
                .andExpect(jsonPath("$.environmentId").doesNotExist());
        mvc.perform(post("/api/v1/calendars").contentType("application/json").content("{\"name\":\"" + nom + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.global").value(true));
        mvc.perform(get("/api/v1/connexions")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name=='" + nom + "')]").exists());
        mvc.perform(get("/api/v1/calendars")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name=='" + nom + "')]").exists());
        // objets globaux : visibles de tous les environnements, donc retirés pour ne pas fausser les autres tests
        connexions.findByName(nom).ifPresent(connexions::delete);
        calendriersPourNettoyage.findByName(nom).ifPresent(calendriersPourNettoyage::delete);
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.CalendarRepository calendriersPourNettoyage;

    @Test
    void calendrierEnDoublonDonne409() throws Exception {
        Environment env = environnements.save(new Environment("CD" + System.nanoTime() % 1_000_000_000L));
        String corps = "{\"environmentId\":" + env.getId() + ",\"name\":\"ouvres" + System.nanoTime() + "\"}";
        mvc.perform(post("/api/v1/calendars").contentType("application/json").content(corps)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/calendars").contentType("application/json").content(corps)).andExpect(status().isConflict());
    }
}
