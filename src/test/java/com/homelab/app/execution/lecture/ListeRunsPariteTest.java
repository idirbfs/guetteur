package com.homelab.app.execution.lecture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Production;
import com.homelab.app.runs.FiltresRuns;
import com.homelab.app.runs.ListeRuns;
import com.homelab.app.runs.ListeRuns.PageRuns;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AccesDeTest;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Page Runs en mode redis : le jeu de référence est lu dans postgres (ce que le mode postgres sert), puis déplacé dans le
 * magasin avec les mêmes identifiants : toutes les pages (lignes et curseurs) doivent être identiques, que les runs soient
 * dans l'archive, dans le magasin, ou dans les deux (le magasin l'emporte, sans doublon).
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
@Transactional
class ListeRunsPariteTest {

    @Autowired ListeRuns liste;
    @Autowired JeuDeParite jeux;
    @Autowired AppAuth auth;
    @Autowired ObjectMapper json;

    @BeforeEach
    @AfterEach
    void vider() {
        jeux.viderLeMagasin();
    }

    static Stream<Arguments> cas() {
        List<Arguments> l = new ArrayList<>();
        for (String tri : List.of("debut", "fin", "duree", "retard")) {
            for (int taille : List.of(1, 3, 50)) {
                l.add(Arguments.of("tri " + tri + " taille " + taille, Map.<String, String>of(), tri, taille));
            }
        }
        Map<String, Map<String, String>> filtres = new java.util.LinkedHashMap<>();
        filtres.put("statuts", Map.of("statuts", "DONE_KO,RUNNING"));
        filtres.put("types", Map.of("types", "HTTP,K8S_JOB"));
        filtres.put("code de sortie", Map.of("codeSortie", "0"));
        filtres.put("tentatives", Map.of("tentativesMin", "2"));
        filtres.put("durée min", Map.of("dureeMin", "90000"));
        filtres.put("durée max", Map.of("dureeMax", "60000"));
        filtres.put("retard", Map.of("retardMin", "50"));
        filtres.put("texte", Map.of("texte", "HTTP-par-b"));
        filtres.put("détails", Map.of("detailsTexte", "BOOM"));
        filtres.put("forcés", Map.of("forces", "true"));
        filtres.put("orphelins", Map.of("orphelins", "true"));
        filtres.put("instance", Map.of("instances", "pod-a"));
        filtres.put("période étroite", Map.of("du", "2026-11-23T09:00:00Z", "au", "2026-11-23T09:40:00Z"));
        for (var e : filtres.entrySet()) {
            for (String tri : List.of("debut", "fin")) {
                l.add(Arguments.of("filtre " + e.getKey() + " tri " + tri, e.getValue(), tri, 2));
            }
        }
        return l.stream();
    }

    private FiltresRuns filtres(JeuDeParite.Jeu j, Map<String, String> supplement) {
        Map<String, String> p = new HashMap<>();
        p.put("du", "2026-11-18T00:00:00Z");
        p.put("au", "2026-11-24T00:00:00Z");
        p.put("chaines", j.a.getId() + "," + j.b.getId());
        p.putAll(supplement);
        return FiltresRuns.depuis(p, JeuDeParite.T);
    }

    /** Toutes les pages, une chaîne JSON par page (lignes et curseur compris). */
    private List<String> pages(FiltresRuns f, String tri, int taille, AppAuth.Acces acces) throws Exception {
        List<String> res = new ArrayList<>();
        String curseur = null;
        do {
            PageRuns p = liste.lire(f, ListeRuns.Tri.depuis(tri), taille, curseur, acces);
            res.add(json.writeValueAsString(p));
            curseur = p.suivant();
        } while (curseur != null && res.size() < 100);
        return res;
    }

    private int lignes(List<String> pages) throws Exception {
        int n = 0;
        for (String page : pages) {
            n += json.readTree(page).get("lignes").size();
        }
        return n;
    }

    private AppAuth.Acces tout() {
        return auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cas")
    void memesPagesQuePostgres(String nom, Map<String, String> supplement, String tri, int taille) throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        FiltresRuns f = filtres(j, supplement);
        List<String> attendu = pages(f, tri, taille, tout());
        assertThat(lignes(attendu)).as("le cas doit sélectionner au moins une ligne").isPositive();

        jeux.verserDansLeMagasin(j);
        assertThat(pages(f, tri, taille, tout())).as("dans les deux (le magasin l'emporte)").isEqualTo(attendu);

        jeux.viderPostgres(j);
        assertThat(pages(f, tri, taille, tout())).as("dans le magasin seul").isEqualTo(attendu);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cas")
    void archiveEtMagasinMelanges(String nom, Map<String, String> supplement, String tri, int taille) throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        FiltresRuns f = filtres(j, supplement);
        List<String> attendu = pages(f, tri, taille, tout());
        assertThat(lignes(attendu)).isPositive();

        jeux.verserDansLeMagasin(j);
        // une production sur deux ne vit plus que dans le magasin, les autres restent dans l'archive ET le magasin
        List<Production> moitie = new ArrayList<>();
        for (int i = 0; i < j.productions.size(); i += 2) {
            moitie.add(j.productions.get(i));
        }
        jeux.viderPostgres(moitie);
        assertThat(pages(f, tri, taille, tout())).isEqualTo(attendu);
    }

    @Test
    void droitsAppliquesAuMagasin() throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        FiltresRuns f = filtres(j, Map.of());
        List<AppAuth.Acces> acces = List.of(AccesDeTest.portees("APP:" + j.a.getId()),
                AccesDeTest.portees("APP:" + j.b.getId(), "ENV:autre"), AccesDeTest.portees("ENV:" + j.env.getCode()),
                AccesDeTest.portees("APP:abc"), AccesDeTest.portees("ENV:inconnu"));
        List<List<String>> attendu = new ArrayList<>();
        for (AppAuth.Acces a : acces) {
            attendu.add(pages(f, "debut", 3, a));
        }
        assertThat(lignes(attendu.get(0))).isPositive();
        assertThat(lignes(attendu.get(2))).isGreaterThan(lignes(attendu.get(0)));
        assertThat(lignes(attendu.get(3))).isZero();
        jeux.verserDansLeMagasin(j);
        jeux.viderPostgres(j);
        for (int i = 0; i < acces.size(); i++) {
            assertThat(pages(f, "debut", 3, acces.get(i))).as("accès " + i).isEqualTo(attendu.get(i));
        }
    }

    @Test
    void archiveSeuleEnModeRedisMagasinVide() throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        FiltresRuns f = filtres(j, Map.of());
        List<String> attendu = pages(f, "debut", 3, tout());
        assertThat(attendu).hasSizeGreaterThan(1);
        // magasin vide : l'archive répond seule, comme avant
        assertThat(pages(f, "debut", 3, tout())).isEqualTo(attendu);
    }

    @Test
    void archiveMasqueeParLeMagasinNeLaissePasDePageIncomplete() throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        FiltresRuns f = filtres(j, Map.of());
        int total = 0;
        for (String page : pages(f, "debut", 50, tout())) {
            total = json.readTree(page).get("lignes").size();
        }
        jeux.verserDansLeMagasin(j);
        // taille 2 : les lignes de l'archive sont toutes masquées, la liste doit se poursuivre par le magasin sans trou
        int lues = 0;
        for (String page : pages(f, "debut", 2, tout())) {
            lues += json.readTree(page).get("lignes").size();
        }
        assertThat(lues).isEqualTo(total);
    }
}
