package com.homelab.guetteur.livestatus;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public final class Analyseur {

    /** En-têtes sans effet sur le contenu des lignes : conservés pour le serveur et l'exécution. */
    private static final Set<String> ENTETES = Set.of("Sort", "Limit", "Offset", "ResponseHeader", "OutputFormat",
            "ColumnHeaders", "KeepAlive", "AuthUser", "Localtime");

    private Analyseur() {
    }

    public static Demande analyser(List<String> lignes) {
        String premiere = lignes.isEmpty() ? "" : lignes.getFirst();
        if (premiere.startsWith("COMMAND ")) {
            return new Commande(premiere.substring(8));
        }
        if (!premiere.startsWith("GET ")) {
            throw new ErreurLql(400, "demande inconnue : " + premiere);
        }
        List<String> colonnes = new ArrayList<>();
        List<Predicate<Map<String, Object>>> filtres = new ArrayList<>();
        List<Stat> stats = new ArrayList<>();
        Set<String> citees = new LinkedHashSet<>();
        Map<String, String> entetes = new LinkedHashMap<>();
        for (String ligne : lignes.subList(1, lignes.size())) {
            int deuxPoints = ligne.indexOf(':');
            if (deuxPoints < 0) {
                throw new ErreurLql(400, "ligne illisible : " + ligne);
            }
            String nom = ligne.substring(0, deuxPoints);
            String valeur = ligne.substring(deuxPoints + 1).strip();
            switch (nom) {
                case "Columns" -> {
                    for (String c : valeur.split("\\s+")) {
                        colonnes.add(c);
                        citees.add(c);
                    }
                }
                case "Filter" -> filtres.add(filtre(valeur, citees));
                case "And" -> combiner(filtres, entier(nom, valeur), true);
                case "Or" -> combiner(filtres, entier(nom, valeur), false);
                case "Negate" -> filtres.add(depiler(filtres, nom).negate());
                case "Stats" -> stats.add(stat(valeur, citees));
                case "StatsAnd" -> combinerStats(stats, entier(nom, valeur), true);
                case "StatsOr" -> combinerStats(stats, entier(nom, valeur), false);
                case "StatsNegate" -> {
                    if (stats.isEmpty()) {
                        throw new ErreurLql(400, "StatsNegate sans Stats");
                    }
                    stats.add(new Stat(null, null, stats.removeLast().filtre().negate()));
                }
                default -> {
                    if (!ENTETES.contains(nom)) {
                        throw new ErreurLql(400, "en-tête inconnu : " + nom);
                    }
                    if (nom.equals("Sort")) {
                        // plusieurs Sort : conservés dans l'ordre
                        citees.add(valeur.split("\\s+")[0]);
                        entetes.merge(nom, valeur, (a, b) -> a + "\n" + b);
                    } else {
                        if (nom.equals("Limit") || nom.equals("Offset")) {
                            entier(nom, valeur);
                        }
                        entetes.put(nom, valeur);
                    }
                }
            }
        }
        Predicate<Map<String, Object>> tout = l -> true;
        for (var f : filtres) {
            tout = tout.and(f);
        }
        return new Requete(premiere.substring(4).strip(), colonnes, tout, stats, citees, entetes);
    }

    private static Stat stat(String valeur, Set<String> citees) {
        String[] mots = valeur.split("\\s+");
        if (mots.length == 2 && Set.of("sum", "min", "max", "avg").contains(mots[0])) {
            citees.add(mots[1]);
            return new Stat(mots[0], mots[1], l -> true);
        }
        return new Stat(null, null, filtre(valeur, citees));
    }

    private static Predicate<Map<String, Object>> filtre(String expression, Set<String> citees) {
        String[] mots = expression.split(" ", 3);
        if (mots.length < 2) {
            throw new ErreurLql(400, "filtre illisible : " + expression);
        }
        String colonne = mots[0];
        String operateur = mots[1];
        String attendu = mots.length == 3 ? mots[2] : "";
        citees.add(colonne);
        boolean inverse = operateur.startsWith("!");
        Predicate<Object> test = switch (inverse ? operateur.substring(1) : operateur) {
            case "=" -> v -> v instanceof Collection<?> c ? attendu.isEmpty() && c.isEmpty() : comparer(v, attendu) == 0;
            case "=~" -> v -> String.valueOf(v).equalsIgnoreCase(attendu);
            case "~" -> expressionReguliere(attendu, 0);
            case "~~" -> expressionReguliere(attendu, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            case "<" -> v -> comparer(v, attendu) < 0;
            case ">" -> v -> comparer(v, attendu) > 0;
            case "<=" -> v -> comparer(v, attendu) <= 0;
            // sur une liste, >= signifie « contient »
            case ">=" -> v -> v instanceof Collection<?> c ? c.stream().anyMatch(e -> comparer(e, attendu) == 0)
                    : comparer(v, attendu) >= 0;
            default -> throw new ErreurLql(400, "opérateur inconnu : " + operateur);
        };
        Predicate<Map<String, Object>> ligne = l -> test.test(l.getOrDefault(colonne, ""));
        return inverse ? ligne.negate() : ligne;
    }

    private static Predicate<Object> expressionReguliere(String motif, int options) {
        try {
            Pattern p = Pattern.compile(motif, options);
            return v -> p.matcher(String.valueOf(v)).find();
        } catch (PatternSyntaxException e) {
            throw new ErreurLql(400, "expression invalide : " + motif);
        }
    }

    private static int comparer(Object valeur, String attendu) {
        if (valeur instanceof Number n) {
            try {
                return Double.compare(n.doubleValue(), Double.parseDouble(attendu));
            } catch (NumberFormatException e) {
                throw new ErreurLql(400, "nombre attendu : " + attendu);
            }
        }
        return String.valueOf(valeur).compareTo(attendu);
    }

    private static void combiner(List<Predicate<Map<String, Object>>> pile, int n, boolean et) {
        Predicate<Map<String, Object>> r = l -> et;
        for (int i = 0; i < n; i++) {
            var f = depiler(pile, et ? "And" : "Or");
            r = et ? r.and(f) : r.or(f);
        }
        pile.add(r);
    }

    private static void combinerStats(List<Stat> stats, int n, boolean et) {
        if (n > stats.size()) {
            throw new ErreurLql(400, "pas assez de Stats à combiner : " + n);
        }
        var pile = new ArrayList<Predicate<Map<String, Object>>>();
        for (int i = 0; i < n; i++) {
            pile.add(stats.removeLast().filtre());
        }
        combiner(pile, n, et);
        stats.add(new Stat(null, null, pile.getFirst()));
    }

    private static Predicate<Map<String, Object>> depiler(List<Predicate<Map<String, Object>>> pile, String entete) {
        if (pile.isEmpty()) {
            throw new ErreurLql(400, "pas assez de filtres pour " + entete);
        }
        return pile.removeLast();
    }

    private static int entier(String entete, String valeur) {
        try {
            int n = Integer.parseInt(valeur);
            if (n >= 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // message commun ci-dessous
        }
        throw new ErreurLql(400, entete + " : entier positif attendu, reçu « " + valeur + " »");
    }
}
