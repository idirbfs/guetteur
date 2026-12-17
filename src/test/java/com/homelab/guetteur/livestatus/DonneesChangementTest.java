package com.homelab.guetteur.livestatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.Partage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DonneesChangementTest {

    private static Configuration.Supervise hote(String nom, String commande) {
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", commande, List.of(commande), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1);
    }

    private static Configuration.Supervise service(String hote, String nom) {
        return new Configuration.Supervise(hote, nom, hote, "127.0.0.1", "ping", List.of("ping"), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1);
    }

    private static Configuration complete() {
        var hotes = List.of(hote("h1", "ping"), hote("h2", "ping"), hote("h3", "http"), hote("h4", "ping"));
        var services = new ArrayList<Configuration.Supervise>();
        hotes.forEach(h -> {
            services.add(service(h.hote(), "a"));
            services.add(service(h.hote(), "b"));
        });
        return new Configuration(hotes, services);
    }

    private static Configuration seulement(Configuration c, String... hotes) {
        return Partage.restreindre(c, Set.of(hotes)::contains);
    }

    private static List<String> noms(Donnees d, String table, String colonne) {
        return d.table(table).orElseThrow().lignes().stream().map(l -> (String) l.get(colonne)).sorted().toList();
    }

    @Test
    void unHoteQuiResteGardeSonObjetEtSonEtat() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1", "h2"));
        var h1 = donnees.trouver("h1", "").orElseThrow();
        h1.ligne().maj(Map.of("state", 2, "plugin_output", "casse", "has_been_checked", 1));
        var service = donnees.trouver("h1", "a").orElseThrow();

        var changement = donnees.appliquer(seulement(c, "h1", "h3"));

        assertSame(h1, donnees.trouver("h1", "").orElseThrow());
        assertSame(service, donnees.trouver("h1", "a").orElseThrow());
        assertEquals("casse", h1.ligne().get("plugin_output"));
        assertEquals(2, donnees.trouver("h1", "a").orElseThrow().ligne().get("host_state"));
        assertEquals(List.of("h3"), changement.ajoutes().stream().filter(s -> s.definition().service() == null)
                .map(s -> s.definition().hote()).toList());
        assertEquals(List.of("h2"), changement.retires().stream().filter(s -> s.definition().service() == null)
                .map(s -> s.definition().hote()).toList());
    }

    @Test
    void lesTablesLesRecherchesEtLesCompteursSuiventLesHotes() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1", "h2"));
        assertEquals(List.of("h1", "h2"), noms(donnees, "hosts", "name"));
        assertEquals(4, donnees.table("services").orElseThrow().lignes().size());
        assertEquals(List.of("ping"), noms(donnees, "commands", "name"));

        donnees.appliquer(seulement(c, "h3", "h4"));

        assertEquals(List.of("h3", "h4"), noms(donnees, "hosts", "name"));
        assertEquals(4, donnees.table("services").orElseThrow().lignes().size());
        assertEquals(List.of("http", "ping"), noms(donnees, "commands", "name"));
        assertTrue(donnees.trouver("h1", "").isEmpty());
        assertTrue(donnees.trouver("h1", "a").isEmpty());
        assertEquals(2, donnees.services("h3").size());
        assertEquals(6, donnees.surveilles().size());
        assertEquals(2, donnees.trouver("h3", "").orElseThrow().ligne().get("num_services"));
    }

    @Test
    void lesReglagesGenerauxNeChangentPas() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1"));
        var statut = donnees.statut();
        statut.maj(Map.of("enable_notifications", 0));
        donnees.appliquer(seulement(c, "h2"));
        assertSame(statut, donnees.statut());
        assertEquals(0, donnees.statut().get("enable_notifications"));
    }

    @Test
    void lesEcouteursSontPrevenusRetraitsEnPremierDuDernierAuPremier() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1", "h2"));
        var journal = new ArrayList<String>();
        for (String nom : List.of("A", "B")) {
            donnees.surChangement(new Donnees.Ecouteur() {
                @Override
                public void ajoutes(List<Donnees.Surveille> objets) {
                    journal.add(nom + "+" + objets.size());
                }

                @Override
                public void retires(List<Donnees.Surveille> objets) {
                    journal.add(nom + "-" + objets.size());
                }
            });
        }
        donnees.appliquer(seulement(c, "h2", "h3"));
        assertEquals(List.of("B-3", "A-3", "A+3", "B+3"), journal);
        journal.clear();
        donnees.appliquer(seulement(c, "h2", "h3"));
        assertEquals(List.of(), journal, "rien n'a changé");
    }

    @Test
    void unHoteDontLesServicesChangentEstRecree() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1"));
        var avant = donnees.trouver("h1", "").orElseThrow();
        var hotes = c.hotes().stream().filter(h -> h.hote().equals("h1")).toList();
        var services = new ArrayList<>(c.services().stream().filter(s -> s.hote().equals("h1")).toList());
        services.add(service("h1", "c"));
        var changement = donnees.appliquer(new Configuration(hotes, services));
        assertTrue(donnees.trouver("h1", "").orElseThrow() != avant);
        assertEquals(3, donnees.services("h1").size());
        assertEquals(3, changement.retires().size());
        assertEquals(4, changement.ajoutes().size());
    }

    @Test
    void lesCommandesDesAutresHotesNeFuitentPas() {
        var donnees = new Donnees(seulement(complete(), "h1"));
        assertEquals(Set.of("ping"), donnees.table("commands").orElseThrow().lignes().stream()
                .map(l -> (String) l.get("name")).collect(Collectors.toSet()));
    }

    @Test
    void laConfigurationChangeeEstAnnonceeApresLesRetraitsEtLesAjoutsEtSeulementSiElleChange() {
        var c = complete();
        var donnees = new Donnees(seulement(c, "h1", "h2"));
        var appels = new ArrayList<String>();
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(List<Donnees.Surveille> objets) {
                appels.add("ajoutes");
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                appels.add("retires");
            }

            @Override
            public void configurationChangee() {
                appels.add("configuration");
            }
        });
        donnees.appliquer(seulement(c, "h1", "h2"));
        assertEquals(List.of(), appels, "rien n'a changé");
        donnees.appliquer(seulement(c, "h2", "h3"));
        assertEquals(List.of("retires", "ajoutes", "configuration"), appels);
    }

    @Test
    void unHoteDontLaCommandeChangeEstRecreeSansToucherAuxAutres() {
        var c = complete();
        var donnees = new Donnees(c);
        var h1 = donnees.trouver("h1", null).orElseThrow();
        var h2 = donnees.trouver("h2", null).orElseThrow();
        var hotes = new ArrayList<>(c.hotes());
        hotes.set(0, hote("h1", "http"));
        donnees.appliquer(new Configuration(hotes, c.services()));
        assertTrue(donnees.trouver("h1", null).orElseThrow() != h1, "définition changée : objet neuf");
        assertSame(h2, donnees.trouver("h2", null).orElseThrow());
    }
}
