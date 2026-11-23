package com.homelab.app.execution.lecture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.runs.FiltresRuns;
import com.homelab.app.runs.StatistiquesRuns;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.execution.lecture.LecteurPostgres;
import com.homelab.app.web.AccesDeTest;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Statistiques de la page Runs en mode redis : la section « en cours » lue dans le magasin égale celle de postgres. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire",
        "scheduler.runs.stats-cache-ms=0"})
@Transactional
class StatistiquesRunsPariteTest {

    @Autowired StatistiquesRuns statistiques;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.homelab.app.scheduler.ClockService horloge;
    @Autowired com.homelab.app.scheduler.SchedulerProperties proprietes;
    @Autowired JeuDeParite jeux;
    @Autowired AppAuth auth;
    @Autowired ObjectMapper json;

    @BeforeEach
    @AfterEach
    void vider() {
        jeux.viderLeMagasin();
    }

    private FiltresRuns filtres(JeuDeParite.Jeu j, Map<String, String> supplement) {
        Map<String, String> p = new HashMap<>();
        p.put("du", "2026-11-18T00:00:00Z");
        p.put("au", "2026-11-24T00:00:00Z");
        p.put("chaines", j.a.getId() + "," + j.b.getId());
        p.putAll(supplement);
        return FiltresRuns.depuis(p, JeuDeParite.T);
    }

    /** Réponse du mode postgres : mêmes requêtes, façade sans magasin (l'état d'exécution est lu dans la table run). */
    private JsonNode postgres(FiltresRuns f, AppAuth.Acces acces) {
        return json.valueToTree(new StatistiquesRuns(jdbc, horloge, proprietes, new LecteurPostgres()).calculer(f, acces));
    }

    /** Réponse du mode redis : l'état d'exécution est lu dans le magasin. */
    private JsonNode redis(FiltresRuns f, AppAuth.Acces acces) {
        return json.valueToTree(statistiques.calculer(f, acces));
    }

    @Test
    void enCoursIdentiqueAPostgres() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        AppAuth.Acces tout = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        JsonNode attendu = postgres(filtres(j, Map.of()), tout);
        // jeu : r32 et r34 RUNNING (HTTP et AGENT), r33 PENDING, r61 PENDING
        assertThat(attendu.get("enCours").get("enCours").asLong()).isEqualTo(2);
        assertThat(attendu.get("enCours").get("enAttente").asLong()).isEqualTo(2);
        assertThat(attendu.get("enCours").get("parAgent")).hasSize(1);
        assertThat(attendu.get("enCours").get("parInstance")).hasSize(1);

        // sans le magasin, le mode redis ne lit pas les runs actifs dans postgres (un run est actif OU archivé)
        assertThat(redis(filtres(j, Map.of()), tout).get("enCours").get("enCours").asLong()).isZero();
        jeux.verserDansLeMagasin(j);
        jeux.viderPostgres(j);
        assertThat(redis(filtres(j, Map.of()), tout)).isEqualTo(attendu);
    }

    @Test
    void enCoursFiltreEtRestreintParLesDroits() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        AppAuth.Acces tout = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        Map<String, Map<String, String>> variantes = new java.util.LinkedHashMap<>();
        variantes.put("types", Map.of("types", "AGENT,K8S_JOB"));
        variantes.put("statuts", Map.of("statuts", "RUNNING"));
        variantes.put("chaine B", Map.of("chaines", String.valueOf(j.b.getId())));
        variantes.put("instances", Map.of("instances", "pod-b"));
        variantes.put("agents", Map.of("agents", String.valueOf(j.agent.getId())));
        Map<String, JsonNode> attendu = new java.util.LinkedHashMap<>();
        variantes.forEach((nom, v) -> attendu.put(nom, postgres(filtres(j, v), tout)));
        AppAuth.Acces restreint = AccesDeTest.portees("APP:" + j.b.getId());
        JsonNode attenduRestreint = postgres(filtres(j, Map.of()), restreint);
        assertThat(attenduRestreint.get("enCours").get("enCours").asLong()).isZero();

        jeux.verserDansLeMagasin(j);
        jeux.viderPostgres(j);
        variantes.forEach((nom, v) -> assertThat(redis(filtres(j, v), tout)).as(nom).isEqualTo(attendu.get(nom)));
        assertThat(redis(filtres(j, Map.of()), restreint)).isEqualTo(attenduRestreint);
    }
}
