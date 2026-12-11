package com.homelab.guetteur.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PartageTest {

    private static Configuration.Options options(Map<String, String> variables, List<String> parents) {
        var d = Configuration.Options.DEFAUT;
        return new Configuration.Options(d.contacts(), d.groupesContacts(), d.groupes(), d.intervalleNotification(),
                d.delaiNotification(), d.periodeNotification(), d.optionsNotification(), d.notifications(), d.flapping(),
                d.seuilBas(), d.seuilHaut(), parents, d.fraicheur(), d.seuilFraicheur(), d.actifs(), d.passifs(),
                d.periodeControle(), variables, d.notes(), d.urlNotes(), d.urlAction(), d.zone());
    }

    private static Configuration.Supervise hote(String nom, Map<String, String> variables, List<String> parents) {
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", "c", List.of("c"), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1, options(variables, parents));
    }

    private static Configuration.Supervise hote(String nom) {
        return hote(nom, Map.of(), List.of());
    }

    private static Configuration.Supervise service(String hote, String nom, Map<String, String> variables) {
        return new Configuration.Supervise(hote, nom, hote, "127.0.0.1", "c", List.of("c"), Duration.ofMinutes(1),
                Duration.ofMinutes(1), 1, options(variables, List.of()));
    }

    private static Configuration configuration(List<Configuration.Supervise> hotes,
            List<Configuration.Supervise> services) {
        return new Configuration(hotes, services);
    }

    private static List<String> noms(Configuration c) {
        return c.hotes().stream().map(Configuration.Supervise::hote).toList();
    }

    private static Configuration quatreHotes() {
        var hotes = List.of(hote("a"), hote("b"), hote("c"), hote("d"));
        var services = new ArrayList<Configuration.Supervise>();
        hotes.forEach(h -> services.add(service(h.hote(), "s", Map.of())));
        return configuration(hotes, services);
    }

    @Test
    void sansPartageLaConfigurationEstInchangee() {
        var c = quatreHotes();
        assertSame(c, Partage.restreindre(c, 0, 1));
    }

    @Test
    void lesDeuxMoitiesSontDisjointesEtCompletes() {
        var c = quatreHotes();
        var zero = Partage.restreindre(c, 0, 2);
        var un = Partage.restreindre(c, 1, 2);
        var union = new ArrayList<>(noms(zero));
        union.addAll(noms(un));
        assertEquals(Set.of("a", "b", "c", "d"), Set.copyOf(union));
        assertEquals(4, union.size(), "aucun hôte en double");
        assertEquals(Math.floorMod("a".hashCode(), 2), noms(un).contains("a") ? 1 : 0);
        zero.services().forEach(s -> assertTrue(noms(zero).contains(s.hote()), "un service suit son hôte"));
        assertEquals(4, zero.services().size() + un.services().size());
    }

    @Test
    void lEtiquetteLEmporteSurLeHash() {
        int natif = Math.floorMod("a".hashCode(), 2);
        int autre = 1 - natif;
        var c = configuration(List.of(hote("a", Map.of("REPLICA", String.valueOf(autre)), List.of())), List.of());
        assertEquals(autre, Partage.proprietaire(c.hotes().getFirst(), 2));
        assertEquals(List.of("a"), noms(Partage.restreindre(c, autre, 2)));
        assertEquals(List.of(), noms(Partage.restreindre(c, natif, 2)));
    }

    @Test
    void uneEtiquetteInvalideEstRefuseeAvecLeNomDeLHote() {
        for (String valeur : List.of("a", "2", "-1")) {
            var c = configuration(List.of(hote("zeta", Map.of("REPLICA", valeur), List.of())), List.of());
            var erreur = assertThrows(ErreurConfiguration.class, () -> Partage.verifier(c, 2));
            assertTrue(erreur.getMessage().contains("zeta") && erreur.getMessage().contains("« " + valeur + " »"),
                    erreur.getMessage());
        }
    }

    @Test
    void uneEtiquetteSurUnServiceEstRefusee() {
        var c = configuration(List.of(hote("h")), List.of(service("h", "s", Map.of("REPLICA", "1"))));
        var erreur = assertThrows(ErreurConfiguration.class, () -> Partage.verifier(c, 2));
        assertTrue(erreur.getMessage().contains("h/s") && erreur.getMessage().contains("poser _REPLICA sur l'hôte"),
                erreur.getMessage());
    }

    @Test
    void unParentOuUneDependanceAChevalSontRefuses() {
        var parent = configuration(List.of(hote("enfant", Map.of("REPLICA", "0"), List.of("pere")),
                hote("pere", Map.of("REPLICA", "1"), List.of())), List.of());
        var erreur = assertThrows(ErreurConfiguration.class, () -> Partage.verifier(parent, 2));
        assertTrue(erreur.getMessage().contains("enfant") && erreur.getMessage().contains("pere"), erreur.getMessage());

        var dependance = new Configuration(
                List.of(hote("m", Map.of("REPLICA", "0"), List.of()), hote("d", Map.of("REPLICA", "1"), List.of())),
                List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(),
                List.of(new Configuration.Dependance("m\n", "d\n", Set.of(), Set.of())));
        var erreur2 = assertThrows(ErreurConfiguration.class, () -> Partage.verifier(dependance, 2));
        assertTrue(erreur2.getMessage().contains("m") && erreur2.getMessage().contains("d"), erreur2.getMessage());

        var ensemble = configuration(List.of(hote("enfant", Map.of("REPLICA", "1"), List.of("pere")),
                hote("pere", Map.of("REPLICA", "1"), List.of())), List.of());
        Partage.verifier(ensemble, 2);
    }

    @Test
    void unGroupeSansMembreDuPodResteDefini() {
        var c = new Configuration(List.of(hote("x", Map.of("REPLICA", "1"), List.of())), List.of(),
                Map.of("g", new Configuration.Groupe("g", "g", List.of("x"))), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), List.of(), List.of());
        var zero = Partage.restreindre(c, 0, 2);
        assertEquals(List.of(), zero.groupesHotes().get("g").membres());
        assertEquals(List.of("x"), Partage.restreindre(c, 1, 2).groupesHotes().get("g").membres());
    }

    @Test
    void lesEscaladesEtDependancesLocalesSontGardees() {
        var c = new Configuration(
                List.of(hote("m", Map.of("REPLICA", "0"), List.of()), hote("d", Map.of("REPLICA", "0"), List.of()),
                        hote("z", Map.of("REPLICA", "1"), List.of())),
                List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(new Configuration.Escalade("m", "", 1, 0, Duration.ofMinutes(1), "24x7", Set.of(), Set.of(),
                        Set.of()),
                        new Configuration.Escalade("z", "", 1, 0, Duration.ofMinutes(1), "24x7", Set.of(), Set.of(),
                                Set.of())),
                List.of(new Configuration.Dependance("m\n", "d\n", Set.of(), Set.of())));
        var zero = Partage.restreindre(c, 0, 2);
        var un = Partage.restreindre(c, 1, 2);
        assertEquals(1, zero.escalades().size());
        assertEquals("m", zero.escalades().getFirst().hote());
        assertEquals(1, zero.dependances().size());
        assertEquals(1, un.escalades().size());
        assertEquals(0, un.dependances().size());
    }

    @Test
    void indiceAuto() {
        assertEquals(1, Partage.indice("auto", "guetteur-1", 2));
        assertEquals(0, Partage.indice("auto", "guetteur-0", 2));
        assertEquals(1, Partage.indice("1", "peu importe", 2));
        for (String nom : List.of("guetteur-abc", "guetteur-2", "guetteur")) {
            var erreur = assertThrows(ErreurConfiguration.class, () -> Partage.indice("auto", nom, 2));
            assertTrue(erreur.getMessage().contains(nom), erreur.getMessage());
        }
        assertThrows(ErreurConfiguration.class, () -> Partage.indice("5", "x", 2));
    }

    @Test
    void cleRedis() {
        assertEquals("guetteur:etats", Partage.cleRedis("guetteur:etats", 1, 0));
        assertEquals("guetteur:etats:1", Partage.cleRedis("guetteur:etats", 2, 1));
    }
}
