package com.homelab.guetteur.livestatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnalyseurTest {

    private static Requete requete(String... lignes) {
        return (Requete) Analyseur.analyser(List.of(lignes));
    }

    @Test
    void orCombineLesDeuxDerniersFiltres() {
        var r = requete("GET services", "Columns: description", "Filter: state = 1", "Filter: state = 2", "Or: 2");
        assertTrue(r.filtre().test(Map.of("state", 2)));
        assertFalse(r.filtre().test(Map.of("state", 0)));
        assertEquals(Set.of("description", "state"), r.colonnesCitees());
    }

    @Test
    void filtresRestantsReunisParEtEtNegation() {
        var r = requete("GET services", "Filter: state > 0", "Filter: description ~~ PI", "Negate:");
        assertTrue(r.filtre().test(Map.of("state", 1, "description", "disque")));
        assertFalse(r.filtre().test(Map.of("state", 1, "description", "ping")));
    }

    @Test
    void listeContientEtListeVide() {
        var r = requete("GET hosts", "Filter: groups >= linux");
        assertTrue(r.filtre().test(Map.of("groups", List.of("linux", "web"))));
        assertFalse(r.filtre().test(Map.of("groups", List.of())));
        assertTrue(requete("GET hosts", "Filter: groups =").filtre().test(Map.of("groups", List.of())));
    }

    @Test
    void statsCombineesEtAgregat() {
        var r = requete("GET services", "Stats: state = 0", "Stats: has_been_checked = 1", "StatsAnd: 2",
                "Stats: avg latency");
        assertEquals(2, r.stats().size());
        assertTrue(r.stats().get(0).filtre().test(Map.of("state", 0, "has_been_checked", 1)));
        assertEquals("avg", r.stats().get(1).agregat());
        assertEquals("latency", r.stats().get(1).colonne());
    }

    @Test
    void enteteInconnuEstNomme() {
        var e = assertThrows(ErreurLql.class, () -> Analyseur.analyser(List.of("GET hosts", "Inconnu: 1")));
        assertEquals(400, e.code());
        assertTrue(e.getMessage().contains("Inconnu"));
    }

    @Test
    void operateurInconnuOuPileInsuffisanteRefuses() {
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Filter: name ?? x"));
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Filter: name = x", "Or: 2"));
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Filter: name ~~ ["));
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Limit: abc"));
    }

    @Test
    void commandeReconnue() {
        assertInstanceOf(Commande.class,
                Analyseur.analyser(List.of("COMMAND [1] SCHEDULE_FORCED_SVC_CHECK;h;s;1")));
    }

    @Test
    void expressionCouteuseInterrompue() {
        var r = requete("GET hosts", "Filter: name ~ (.*){20}#");
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),
                () -> assertThrows(ErreurLql.class, () -> r.filtre().test(Map.of("name", "a".repeat(40)))));
    }

    @Test
    void filtresSurListeElementParElement() {
        Map<String, Object> hote = Map.of("services", List.of("ping", "disque"));
        assertTrue(requete("GET hosts", "Filter: services ~~ ^PING$").filtre().test(hote));
        assertFalse(requete("GET hosts", "Filter: services < ping").filtre().test(hote));
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Filter: services <= ping").filtre().test(hote));
        assertThrows(ErreurLql.class, () -> requete("GET hosts", "Filter: services = ping").filtre().test(hote));
    }
}
