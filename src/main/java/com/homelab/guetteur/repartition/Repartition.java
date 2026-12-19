package com.homelab.guetteur.repartition;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.ErreurConfiguration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Répartit les hôtes entre les réplicas vivants. Un hôte garde ses services, et les hôtes liés par un parent ou une
 * dépendance forment une seule {@link Unite} (Livestatus d'un réplica doit voir toute la chaîne). Le calcul minimise la
 * charge de pointe de chaque réplica sur la semaine, en gardant autant que possible chaque unité là où elle était.
 */
public final class Repartition {

    private static final String ETIQUETTE = "REPLICA";

    private Repartition() {
    }

    /** Hôtes indissociables. {@code epingle} : indice imposé par {@code _REPLICA}, ou -1. */
    public record Unite(List<String> hotes, int epingle, double[] charge) {

        double pointe() {
            double max = 0;
            for (double v : charge) {
                max = Math.max(max, v);
            }
            return max;
        }
    }

    /**
     * Les unités de la configuration. {@code _REPLICA} garde son sens : il épingle l'hôte (et son unité) au réplica de
     * cet indice. Refuse une valeur hors de 0 à {@code total - 1}, une étiquette sur un service, et deux étiquettes
     * différentes dans une même unité.
     */
    public static List<Unite> unites(Configuration c, Map<String, double[]> charges, int total) {
        refuserEtiquettesDeServices(c);
        var etiquettes = new HashMap<String, Integer>();
        c.hotes().forEach(h -> etiquettes.put(h.hote(), etiquette(h, total)));
        var unites = new ArrayList<Unite>();
        for (var hotes : blocs(c).values()) {
            unites.add(unite(hotes, etiquettes, charges));
        }
        return unites;
    }

    private static void refuserEtiquettesDeServices(Configuration c) {
        for (var service : c.services()) {
            if (service.options().variables().containsKey(ETIQUETTE)) {
                throw new ErreurConfiguration("service " + service.hote() + "/" + service.service()
                        + " : poser _REPLICA sur l'hôte");
            }
        }
    }

    /** Les hôtes liés par un parent ou une dépendance restent ensemble : un bloc par racine. */
    private static Map<String, List<String>> blocs(Configuration c) {
        var parent = new HashMap<String, String>();
        c.hotes().forEach(h -> parent.put(h.hote(), h.hote()));
        for (var h : c.hotes()) {
            h.options().parents().forEach(p -> lier(parent, h.hote(), p));
        }
        for (var d : c.dependances()) {
            lier(parent, nomHote(d.maitre()), nomHote(d.dependant()));
        }
        var membres = new LinkedHashMap<String, List<String>>();
        for (var h : c.hotes()) {
            membres.computeIfAbsent(racine(parent, h.hote()), r -> new ArrayList<>()).add(h.hote());
        }
        return membres;
    }

    /** Un bloc d'hôtes : son épinglage (le même pour tous ceux qui en portent un) et sa charge cumulée. */
    private static Unite unite(List<String> hotes, Map<String, Integer> etiquettes, Map<String, double[]> charges) {
        int epingle = -1;
        String qui = null;
        double[] charge = new double[Charge.CRENEAUX];
        for (String hote : hotes) {
            int e = etiquettes.get(hote);
            if (e >= 0) {
                if (epingle >= 0 && e != epingle) {
                    throw new ErreurConfiguration("hôtes " + qui + " et " + hote + " liés par un parent ou une dépendance : "
                            + "_REPLICA " + epingle + " et " + e + " ; poser la même variable sur les deux");
                }
                epingle = e;
                qui = hote;
            }
            ajouter(charge, charges.get(hote));
        }
        return new Unite(List.copyOf(hotes), epingle, charge);
    }

    private static void ajouter(double[] total, double[] ajout) {
        if (ajout == null) {
            return;
        }
        for (int t = 0; t < total.length; t++) {
            total[t] += ajout[t];
        }
    }

    /**
     * Distribue les unités entre {@code membres}. Les unités épinglées vont à leur réplica si celui-ci est vivant ; sinon
     * elles sont réparties comme les autres, et {@code avertir} le dit. Les autres, de la plus lourde à la plus légère,
     * gardent leur ancien propriétaire tant qu'il reste sous sa part moyenne plus {@code tolerance} (0,1 : 10 %) ; les autres
     * (réplica disparu, trop chargé, hôte nouveau) vont au réplica dont la pointe de charge reste la plus basse. Peu
     * d'hôtes changent donc de pod.
     */
    public static Map<String, Integer> repartir(List<Unite> unites, List<Integer> membres, Map<String, Integer> precedente,
            double tolerance, Consumer<String> avertir) {
        if (membres.isEmpty()) {
            throw new IllegalArgumentException("aucun réplica vivant");
        }
        var charges = new HashMap<Integer, double[]>();
        membres.forEach(m -> charges.put(m, new double[Charge.CRENEAUX]));
        var resultat = new LinkedHashMap<String, Integer>();
        var libres = poserLesEpingles(unites, membres, charges, resultat, avertir);
        libres.sort(Comparator.comparingDouble(Unite::pointe).reversed().thenComparing(u -> u.hotes().get(0)));
        // d'abord, chacun reste chez son ancien propriétaire tant que celui-ci ne dépasse pas sa part (à la tolérance
        // près) : seuls les hôtes d'un réplica disparu, d'un réplica trop chargé ou nouveaux sont déplacés
        double plafond = (1 + tolerance) * Math.max(moyenne(unites, membres.size()), libres.stream()
                .mapToDouble(Unite::pointe).max().orElse(0));
        var deplaces = new ArrayList<Unite>();
        for (var u : libres) {
            Integer ancien = precedente.get(u.hotes().get(0));
            if (ancien != null && membres.contains(ancien) && pointeAvec(charges.get(ancien), u.charge()) <= plafond + 1e-12) {
                poser(u, ancien, charges, resultat);
            } else {
                deplaces.add(u);
            }
        }
        for (var u : deplaces) {
            poser(u, leMoinsCharge(membres, charges, u), charges, resultat);
        }
        return resultat;
    }

    /** Pose les unités épinglées sur leur réplica vivant ; rend les autres, avec un avertissement pour un épinglage mort. */
    private static List<Unite> poserLesEpingles(List<Unite> unites, List<Integer> membres, Map<Integer, double[]> charges,
            Map<String, Integer> resultat, Consumer<String> avertir) {
        var libres = new ArrayList<Unite>();
        for (var u : unites) {
            if (u.epingle() >= 0 && membres.contains(u.epingle())) {
                poser(u, u.epingle(), charges, resultat);
                continue;
            }
            if (u.epingle() >= 0) {
                avertir.accept("hôte " + u.hotes().get(0) + (u.hotes().size() > 1 ? " et ses liés" : "")
                        + " : _REPLICA " + u.epingle() + " n'est pas vivant, supervisé ailleurs");
            }
            libres.add(u);
        }
        return libres;
    }

    /** Le réplica dont la pointe de charge reste la plus basse avec cette unité ; le premier en cas d'égalité. */
    private static int leMoinsCharge(List<Integer> membres, Map<Integer, double[]> charges, Unite u) {
        int meilleur = -1;
        double pointeMeilleure = Double.MAX_VALUE;
        for (int m : membres) {
            double p = pointeAvec(charges.get(m), u.charge());
            if (p < pointeMeilleure - 1e-12) {
                pointeMeilleure = p;
                meilleur = m;
            }
        }
        return meilleur;
    }

    /**
     * Surcoût de capacité de l'affectation : somme sur la semaine de la charge du réplica le plus chargé, rapportée à la
     * somme des charges moyennes, moins un. 0 : chaque heure est parfaitement répartie ; 0,25 : il faut 25 % de capacité
     * de plus que si elle l'était.
     */
    public static double desequilibre(List<Unite> unites, List<Integer> membres, Map<String, Integer> affectation) {
        var charges = new HashMap<Integer, double[]>();
        membres.forEach(m -> charges.put(m, new double[Charge.CRENEAUX]));
        for (var u : unites) {
            Integer m = affectation.get(u.hotes().get(0));
            if (m != null && charges.containsKey(m)) {
                for (int t = 0; t < Charge.CRENEAUX; t++) {
                    charges.get(m)[t] += u.charge()[t];
                }
            }
        }
        double pire = 0;
        double moyenne = 0;
        for (int t = 0; t < Charge.CRENEAUX; t++) {
            double max = 0;
            double somme = 0;
            for (var charge : charges.values()) {
                max = Math.max(max, charge[t]);
                somme += charge[t];
            }
            pire += max;
            moyenne += somme / membres.size();
        }
        return moyenne == 0 ? 0 : pire / moyenne - 1;
    }

    /** Refuse ce que {@link #unites} refuse, sans calculer de charge. */
    public static void verifier(Configuration c, int total) {
        unites(c, Map.of(), total);
    }

    /** Pointe de la charge moyenne d'un réplica si tout était réparti à l'identique. */
    private static double moyenne(List<Unite> unites, int membres) {
        var somme = new double[Charge.CRENEAUX];
        for (var u : unites) {
            for (int t = 0; t < somme.length; t++) {
                somme[t] += u.charge()[t];
            }
        }
        double max = 0;
        for (double v : somme) {
            max = Math.max(max, v / membres);
        }
        return max;
    }

    private static void poser(Unite u, int membre, Map<Integer, double[]> charges, Map<String, Integer> resultat) {
        var charge = charges.get(membre);
        for (int t = 0; t < charge.length; t++) {
            charge[t] += u.charge()[t];
        }
        u.hotes().forEach(h -> resultat.put(h, membre));
    }

    private static double pointeAvec(double[] charge, double[] ajout) {
        double max = 0;
        for (int t = 0; t < charge.length; t++) {
            max = Math.max(max, charge[t] + ajout[t]);
        }
        return max;
    }

    private static int etiquette(Configuration.Supervise hote, int total) {
        String valeur = hote.options().variables().get(ETIQUETTE);
        if (valeur == null) {
            return -1;
        }
        try {
            int indice = Integer.parseInt(valeur.strip());
            if (indice >= 0 && indice < total) {
                return indice;
            }
        } catch (NumberFormatException e) {
            // refusé ci-dessous
        }
        throw new ErreurConfiguration("hôte " + hote.hote() + " : _REPLICA doit être un entier de 0 à " + (total - 1)
                + ", vu « " + valeur + " »");
    }

    private static void lier(Map<String, String> parent, String a, String b) {
        if (parent.containsKey(a) && parent.containsKey(b)) {
            String ra = racine(parent, a);
            String rb = racine(parent, b);
            if (!ra.equals(rb)) {
                // la plus petite racine l'emporte : le résultat ne dépend pas de l'ordre de lecture
                if (ra.compareTo(rb) < 0) {
                    parent.put(rb, ra);
                } else {
                    parent.put(ra, rb);
                }
            }
        }
    }

    private static String racine(Map<String, String> parent, String hote) {
        String r = hote;
        while (!parent.get(r).equals(r)) {
            r = parent.get(r);
        }
        parent.put(hote, r);
        return r;
    }

    private static String nomHote(String objet) {
        int coupure = objet.indexOf('\n');
        return (coupure < 0 ? objet : objet.substring(0, coupure)).strip();
    }
}
