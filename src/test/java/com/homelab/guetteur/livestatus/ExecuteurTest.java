package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ExecuteurTest {

    private final Donnees donnees = new Donnees();

    private Resultat executer(String... lignes) {
        var requete = (Requete) Analyseur.analyser(List.of(lignes));
        return Executeur.executer(requete, donnees.table(requete.table()).orElseThrow());
    }

    @Test
    void servicePingDeLHoteDeDemonstration() {
        var r = executer("GET services", "Columns: host_name description state plugin_output host_state");
        assertEquals(List.of(List.of("guetteur-demo", "ping", 0, "PING OK - démonstration", 0)), r.lignes());
    }

    @Test
    void compteLesServicesParEtat() {
        var r = executer("GET services", "Stats: state = 0", "Stats: state = 2");
        assertEquals(List.of(List.of(1, 0)), r.lignes());
    }

    @Test
    void statsRegroupeesParColonne() {
        var r = executer("GET services", "Columns: host_name", "Stats: state = 0", "Stats: sum state");
        assertEquals(List.of(List.of("guetteur-demo", 1, 0.0)), r.lignes());
    }

    @Test
    void limiteEtTotalAvantLimite() {
        var r = executer("GET columns", "Columns: table name", "Sort: name asc", "Limit: 2");
        assertEquals(2, r.lignes().size());
        assertTrue(r.total() > 2);
    }

    @Test
    void sansColonnesToutesSontRendues() {
        var r = executer("GET timeperiods");
        assertTrue(r.colonnes().containsAll(List.of("name", "alias", "exclusions", "days", "in")));
        assertEquals(r.colonnes().size(), r.lignes().getFirst().size());
    }

    /** Comme Livestatus : le préfixe de la table est accepté sur ses propres colonnes. */
    @Test
    void lePrefixeDeLaTableEstAccepte() {
        var hotes = executer("GET hosts", "Columns: host_name host_state", "Filter: host_name = guetteur-demo");
        assertEquals(List.of(List.of("guetteur-demo", 0)), hotes.lignes());
        var services = executer("GET services", "Columns: host_name service_description",
                "Filter: service_description = ping");
        assertEquals(List.of(List.of("guetteur-demo", "ping")), services.lignes());
    }

    @Test
    void colonneInconnueEstNommee() {
        var e = assertThrows(ErreurLql.class, () -> executer("GET hosts", "Columns: absente"));
        assertEquals(400, e.code());
        assertTrue(e.getMessage().contains("absente"));
    }

    @Test
    void egaliteEstLitterale() {
        assertEquals(0, executer("GET hosts", "Columns: name", "Filter: name = guetteur.*").total());
    }

    @Test
    void statutAnnonceGuetteur() {
        var r = executer("GET status", "Columns: livestatus_version");
        assertEquals(List.of(List.of("1.0.0-guetteur")), r.lignes());
    }
}
