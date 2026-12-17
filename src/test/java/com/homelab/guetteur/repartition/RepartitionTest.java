package com.homelab.guetteur.repartition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.config.PeriodeHoraire;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RepartitionTest {

    private static Configuration.Options options(String periode, Map<String, String> variables, List<String> parents) {
        var d = Configuration.Options.DEFAUT;
        return new Configuration.Options(d.contacts(), d.groupesContacts(), d.groupes(), d.intervalleNotification(),
                d.delaiNotification(), d.periodeNotification(), d.optionsNotification(), d.notifications(), d.flapping(),
                d.seuilBas(), d.seuilHaut(), parents, d.fraicheur(), d.seuilFraicheur(), d.actifs(), d.passifs(),
                periode, variables, d.notes(), d.urlNotes(), d.urlAction(), d.zone());
    }

    private static Configuration.Supervise hote(String nom, Map<String, String> variables, List<String> parents) {
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", "c", List.of("c"), Duration.ofMinutes(5),
                Duration.ofMinutes(1), 1, options("24x7", variables, parents));
    }

    private static Configuration.Supervise service(String hote, String nom, Duration intervalle, String periode) {
        return new Configuration.Supervise(hote, nom, hote, "127.0.0.1", "c", List.of("c"), intervalle,
                Duration.ofMinutes(1), 1, options(periode, Map.of(), List.of()));
    }

    /** Ouverte du lundi au vendredi de 8 h à 18 h. */
    private static PeriodeHoraire bureau() {
        var jours = new EnumMap<DayOfWeek, List<PeriodeHoraire.Plage>>(DayOfWeek.class);
        for (var jour : List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY,
                DayOfWeek.FRIDAY)) {
            jours.put(jour, List.of(new PeriodeHoraire.Plage(8 * 60, 18 * 60)));
        }
        return new PeriodeHoraire("bureau", "bureau", jours, Map.of(), Map.of());
    }

    private static Configuration configuration(List<Configuration.Supervise> hotes,
            List<Configuration.Supervise> services, List<Configuration.Dependance> dependances) {
        var periodes = Map.of("24x7", PeriodeHoraire.TOUJOURS, "bureau", bureau());
        return new Configuration(hotes, services, Map.of(), Map.of(), Map.of(), Map.of(), periodes, Map.of(), Map.of(),
                List.of(), dependances);
    }

    private static final LocalDate LUNDI = LocalDate.of(2026, 12, 14);

    @Test
    void laChargeSuitLaPeriodeDeControleEtLIntervalle() {
        var c = configuration(List.of(hote("a", Map.of(), List.of())), List.of(
                service("a", "continu", Duration.ofMinutes(1), "24x7"),
                service("a", "bureau", Duration.ofMinutes(1), "bureau")), List.of());
        var charge = Charge.parHote(c, Map.of("a\ncontinu", 6.0, "a\nbureau", 3.0), LUNDI).get("a");
        int lundiMidi = 12;
        int lundiMinuit = 0;
        int samediMidi = 5 * 24 + 12;
        // continu : 6 s toutes les 60 s ; bureau : 3 s toutes les 60 s, ouvert seulement en semaine de 8 h à 18 h ;
        // l'hôte lui-même : plancher 0,05 s toutes les 300 s
        double hote = Charge.PLANCHER / 300;
        assertEquals(0.1 + 0.05 + hote, charge[lundiMidi], 1e-9);
        assertEquals(0.1 + hote, charge[lundiMinuit], 1e-9);
        assertEquals(0.1 + hote, charge[samediMidi], 1e-9);
    }

    @Test
    void sansMesureUnControleCoutePlancherParIntervalle() {
        var c = configuration(List.of(hote("a", Map.of(), List.of())),
                List.of(service("a", "s", Duration.ofSeconds(10), "24x7")), List.of());
        assertEquals(Charge.PLANCHER / 10 + Charge.PLANCHER / 300, Charge.parHote(c, Map.of(), LUNDI).get("a")[3], 1e-9);
    }

    @Test
    void lesHotesLiesParUneDependanceOuUnParentFormentUneSeuleUnite() {
        var hotes = List.of(hote("a", Map.of(), List.of()), hote("b", Map.of(), List.of("a")), hote("c", Map.of(), List.of()),
                hote("d", Map.of(), List.of()));
        var c = configuration(hotes, List.of(), List.of(new Configuration.Dependance("c", "d", java.util.Set.of(),
                java.util.Set.of())));
        var unites = Repartition.unites(c, Map.of(), 2);
        assertEquals(2, unites.size());
        assertTrue(unites.stream().anyMatch(u -> u.hotes().equals(List.of("a", "b"))));
        assertTrue(unites.stream().anyMatch(u -> u.hotes().equals(List.of("c", "d"))));
    }

    @Test
    void uneEtiquetteEpingleTouteLUnite() {
        var hotes = List.of(hote("a", Map.of("REPLICA", "1"), List.of()), hote("b", Map.of(), List.of("a")));
        var unites = Repartition.unites(configuration(hotes, List.of(), List.of()), Map.of(), 2);
        assertEquals(1, unites.get(0).epingle());
        assertEquals(List.of("a", "b"), unites.get(0).hotes());
    }

    @Test
    void deuxEtiquettesDifferentesDansUneUniteSontRefusees() {
        var hotes = List.of(hote("a", Map.of("REPLICA", "0"), List.of()), hote("b", Map.of("REPLICA", "1"), List.of("a")));
        var e = assertThrows(ErreurConfiguration.class,
                () -> Repartition.unites(configuration(hotes, List.of(), List.of()), Map.of(), 2));
        assertTrue(e.getMessage().contains("a et b"), e.getMessage());
    }

    @Test
    void uneEtiquetteHorsBornesEstRefusee() {
        var hotes = List.of(hote("a", Map.of("REPLICA", "2"), List.of()));
        assertThrows(ErreurConfiguration.class,
                () -> Repartition.unites(configuration(hotes, List.of(), List.of()), Map.of(), 2));
    }

    private static Repartition.Unite unite(String nom, int epingle, double... charge) {
        var c = new double[Charge.CRENEAUX];
        java.util.Arrays.fill(c, 0);
        for (int i = 0; i < charge.length; i++) {
            c[i] = charge[i];
        }
        return new Repartition.Unite(List.of(nom), epingle, c);
    }

    private static double[] constante(double v) {
        var c = new double[Charge.CRENEAUX];
        java.util.Arrays.fill(c, v);
        return c;
    }

    private static Repartition.Unite lourde(String nom, double v) {
        return new Repartition.Unite(List.of(nom), -1, constante(v));
    }

    private static double charge(Map<String, Integer> a, int membre, Map<String, Double> poids) {
        return a.entrySet().stream().filter(e -> e.getValue() == membre).mapToDouble(e -> poids.get(e.getKey())).sum();
    }

    @Test
    void lesChargesInegalesSeRepartissentSansRegarderLeNombreDHotes() {
        // un hôte lourd (10) face à dix hôtes légers (1) : deux réplicas à 10 chacun, pas 5 hôtes chacun
        var unites = new ArrayList<Repartition.Unite>();
        var poids = new HashMap<String, Double>();
        unites.add(lourde("gros", 10));
        poids.put("gros", 10.0);
        for (int i = 0; i < 10; i++) {
            unites.add(lourde("petit" + i, 1));
            poids.put("petit" + i, 1.0);
        }
        var a = Repartition.repartir(unites, List.of(0, 1), Map.of(), 0.1, m -> { });
        assertEquals(11, a.size());
        assertEquals(10, charge(a, 0, poids), 1e-9);
        assertEquals(10, charge(a, 1, poids), 1e-9);
    }

    @Test
    void deuxHotesLourdsAUneHeureDifferenteVontSurLeMemeReplica() {
        // a pèse 10 le matin, b pèse 10 le soir : ensemble ils ne dépassent jamais 10, c pèse 10 tout le jour
        var a = new double[Charge.CRENEAUX];
        var b = new double[Charge.CRENEAUX];
        for (int t = 0; t < Charge.CRENEAUX; t++) {
            if (t % 24 < 12) {
                a[t] = 10;
            } else {
                b[t] = 10;
            }
        }
        var unites = List.of(new Repartition.Unite(List.of("a"), -1, a), new Repartition.Unite(List.of("b"), -1, b),
                lourde("c", 10));
        var r = Repartition.repartir(unites, List.of(0, 1), Map.of(), 0.1, m -> { });
        assertEquals(r.get("a"), r.get("b"));
        assertTrue(!r.get("c").equals(r.get("a")));
        assertEquals(0, Repartition.desequilibre(unites, List.of(0, 1), r), 1e-9);
    }

    @Test
    void unHoteEpingleResteSurSonReplica() {
        var unites = List.of(unite("fixe", 1, 5), lourde("a", 1), lourde("b", 1), lourde("c", 1));
        var r = Repartition.repartir(unites, List.of(0, 1), Map.of(), 0.1, m -> { });
        assertEquals(1, r.get("fixe"));
    }

    @Test
    void unEpinglageSurUnReplicaMortEstAvertiEtRepartiAilleurs() {
        var avis = new ArrayList<String>();
        var r = Repartition.repartir(List.of(unite("fixe", 1, 5), lourde("a", 1)), List.of(0, 2), Map.of(), 0.1, avis::add);
        assertTrue(List.of(0, 2).contains(r.get("fixe")));
        assertEquals(1, avis.size());
        assertTrue(avis.get(0).contains("fixe"), avis.get(0));
    }

    @Test
    void quandUnReplicaDisparaitSesHotesSontReprisEtLesAutresNeBougentPas() {
        var unites = new ArrayList<Repartition.Unite>();
        for (int i = 0; i < 30; i++) {
            unites.add(lourde("h" + i, 1));
        }
        var avant = Repartition.repartir(unites, List.of(0, 1, 2), Map.of(), 0.1, m -> { });
        var apres = Repartition.repartir(unites, List.of(0, 1), avant, 0.1, m -> { });
        assertEquals(30, apres.size());
        assertTrue(apres.values().stream().allMatch(m -> m == 0 || m == 1));
        avant.forEach((hote, ancien) -> {
            if (ancien != 2) {
                assertEquals(ancien, apres.get(hote), hote + " ne devait pas bouger");
            }
        });
    }

    @Test
    void unReplicaQuiArriveRecoitSaPartSansBrasserLesAutres() {
        var unites = new ArrayList<Repartition.Unite>();
        for (int i = 0; i < 30; i++) {
            unites.add(lourde("h" + i, 1));
        }
        var avant = Repartition.repartir(unites, List.of(0, 1), Map.of(), 0.1, m -> { });
        var apres = Repartition.repartir(unites, List.of(0, 1, 2), avant, 0.1, m -> { });
        long surLeNouveau = apres.values().stream().filter(m -> m == 2).count();
        assertTrue(surLeNouveau >= 8, "le nouveau réplica doit prendre sa part : " + surLeNouveau);
    }

    @Test
    void lAffectationEstIdentiqueQuelqueSoitLOrdreDesUnites() {
        var unites = new ArrayList<Repartition.Unite>();
        for (int i = 0; i < 20; i++) {
            unites.add(lourde("h" + i, 1 + i % 3));
        }
        var a = Repartition.repartir(unites, List.of(0, 1, 2), Map.of(), 0.1, m -> { });
        var inversees = new ArrayList<>(unites);
        java.util.Collections.reverse(inversees);
        assertEquals(a, Repartition.repartir(inversees, List.of(0, 1, 2), Map.of(), 0.1, m -> { }));
    }

    @Test
    void unHoteAbsentDeLAffectationVaAuMemeReplicaPourTousLesPods() {
        var affectation = new Affectation(1, 0, List.of(0, 2), Map.of("a", 2));
        assertEquals(2, affectation.proprietaire("a"));
        int nouveau = affectation.proprietaire("nouveau");
        assertTrue(nouveau == 0 || nouveau == 2);
        assertEquals(nouveau, new Affectation(7, 5, List.of(0, 2), Map.of()).proprietaire("nouveau"));
    }

    @Test
    void unHoteDontLeProprietaireNEstPlusVivantEstReattribue() {
        var affectation = new Affectation(1, 0, List.of(0, 1), Map.of("a", 2));
        assertTrue(List.of(0, 1).contains(affectation.proprietaire("a")));
    }
}
