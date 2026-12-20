package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Periode;

import java.time.Duration;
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

    /** Bornes d'une requête : lignes, colonnes demandées, et durée qu'une expression régulière peut prendre. */
    public record Limites(int lignesMax, int colonnesMax, Duration dureeRegexMax) {
        public static final Limites DEFAUT = new Limites(5000, 500, Duration.ofSeconds(2));
    }

    private final Limites limites;

    private static final String AND = "And";
    /** En-têtes sans effet sur le contenu des lignes : conservés pour le serveur et l'exécution. */
    private static final Set<String> ENTETES = Set.of("Sort", "Limit", "Offset", "ResponseHeader", "OutputFormat",
            "ColumnHeaders", "KeepAlive", "AuthUser", "Localtime");

    public Analyseur(Limites limites) {
        this.limites = limites;
    }

    /** Avec les bornes par défaut. */
    public static Demande analyser(List<String> lignes) {
        return new Analyseur(Limites.DEFAUT).lire(lignes);
    }

    /** Ce que les lignes d'en-tête d'une requête construisent, au fur et à mesure. */
    private final class Construction {
        final List<String> colonnes = new ArrayList<>();
        final List<Predicate<Map<String, Object>>> filtres = new ArrayList<>();
        final List<Stat> stats = new ArrayList<>();
        final Set<String> citees = new LinkedHashSet<>();
        final Map<String, String> entetes = new LinkedHashMap<>();
        // même pile que les filtres : ce que chacun impose à la colonne « time »
        final List<Periode> periodes = new ArrayList<>();

        void colonnes(String valeur) {
            for (String c : valeur.split("\\s+")) {
                colonnes.add(c);
                citees.add(c);
            }
            if (colonnes.size() > limites.colonnesMax()) {
                throw new ErreurLql(400, "trop de colonnes : " + colonnes.size());
            }
        }

        void filtre(String valeur) {
            filtres.add(Analyseur.this.filtre(valeur, citees));
            periodes.add(periode(valeur));
        }

        void combiner(String nom, String valeur) {
            int n = entier(nom, valeur);
            boolean et = AND.equals(nom);
            Analyseur.this.combiner(filtres, n, et);
            Periode p = null;
            for (int i = 0; i < n; i++) {
                Periode membre = periodes.removeLast();
                p = p == null ? membre : et ? p.et(membre) : p.ou(membre);
            }
            periodes.add(p == null ? Periode.TOUT : p);
        }

        void nier(String nom) {
            filtres.add(depiler(filtres, nom).negate());
            periodes.removeLast();
            periodes.add(Periode.TOUT);
        }

        void nierStat() {
            if (stats.isEmpty()) {
                throw new ErreurLql(400, "StatsNegate sans Stats");
            }
            stats.add(new Stat(null, null, stats.removeLast().filtre().negate()));
        }

        void entete(String nom, String valeur) {
            if (!ENTETES.contains(nom)) {
                throw new ErreurLql(400, "en-tête inconnu : " + nom);
            }
            if ("Sort".equals(nom)) {
                // plusieurs Sort : conservés dans l'ordre
                citees.add(valeur.split("\\s+")[0]);
                entetes.merge(nom, valeur, (a, b) -> a + "\n" + b);
                return;
            }
            if ("Limit".equals(nom) || "Offset".equals(nom)) {
                entier(nom, valeur);
            }
            entetes.put(nom, valeur);
        }

        void ligne(String ligne) {
            int deuxPoints = ligne.indexOf(':');
            if (deuxPoints < 0) {
                throw new ErreurLql(400, "ligne illisible : " + ligne);
            }
            String nom = ligne.substring(0, deuxPoints);
            String valeur = ligne.substring(deuxPoints + 1).strip();
            switch (nom) {
                case "Columns" -> colonnes(valeur);
                case "Filter" -> filtre(valeur);
                case AND, "Or" -> combiner(nom, valeur);
                case "Negate" -> nier(nom);
                case "Stats" -> stats.add(stat(valeur, citees));
                case "StatsAnd" -> combinerStats(stats, entier(nom, valeur), true);
                case "StatsOr" -> combinerStats(stats, entier(nom, valeur), false);
                case "StatsNegate" -> nierStat();
                default -> entete(nom, valeur);
            }
        }
    }

    public Demande lire(List<String> lignes) {
        String premiere = lignes.isEmpty() ? "" : lignes.getFirst();
        if (premiere.startsWith("COMMAND ")) {
            return new Commande(premiere.substring(8));
        }
        if (!premiere.startsWith("GET ")) {
            throw new ErreurLql(400, "demande inconnue : " + premiere);
        }
        if (lignes.size() > limites.lignesMax()) {
            throw new ErreurLql(400, "trop de lignes : " + lignes.size());
        }
        var c = new Construction();
        for (String ligne : lignes.subList(1, lignes.size())) {
            c.ligne(ligne);
        }
        // liste parcourue plutôt que prédicats chaînés : pas de débordement de pile
        Predicate<Map<String, Object>> tout = l -> c.filtres.stream().allMatch(f -> f.test(l));
        return new Requete(premiere.substring(4).strip(), c.colonnes, tout, c.stats, c.citees, c.entetes,
                c.periodes.stream().reduce(Periode.TOUT, Periode::et));
    }

    private Periode periode(String filtre) {
        String[] mots = filtre.split(" ", 3);
        if (mots.length < 3 || !"time".equals(mots[0]) || !mots[2].matches("\\d{1,18}")) {
            return Periode.TOUT;
        }
        long t = Long.parseLong(mots[2]);
        return switch (mots[1]) {
            case "=" -> new Periode(t, t);
            case ">", ">=" -> new Periode(t, Long.MAX_VALUE);
            case "<", "<=" -> new Periode(0, t);
            default -> Periode.TOUT;
        };
    }

    private Stat stat(String valeur, Set<String> citees) {
        String[] mots = valeur.split("\\s+");
        if (mots.length == 2 && Set.of("sum", "min", "max", "avg").contains(mots[0])) {
            citees.add(mots[1]);
            return new Stat(mots[0], mots[1], l -> true);
        }
        return new Stat(null, null, filtre(valeur, citees));
    }

    private Predicate<Map<String, Object>> filtre(String expression, Set<String> citees) {
        String[] mots = expression.split(" ", 3);
        if (mots.length < 2) {
            throw new ErreurLql(400, "filtre illisible : " + expression);
        }
        String colonne = mots[0];
        String operateur = mots[1];
        String attendu = mots.length == 3 ? mots[2] : "";
        citees.add(colonne);
        boolean inverse = operateur.startsWith("!");
        String base = inverse ? operateur.substring(1) : operateur;
        Predicate<Object> test = switch (base) {
            case "=" -> v -> comparer(v, attendu) == 0;
            case "=~" -> v -> String.valueOf(v).equalsIgnoreCase(attendu);
            case "~" -> expressionReguliere(attendu, 0);
            case "~~" -> expressionReguliere(attendu, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            case "<" -> v -> comparer(v, attendu) < 0;
            case ">" -> v -> comparer(v, attendu) > 0;
            case "<=" -> v -> comparer(v, attendu) <= 0;
            case ">=" -> v -> comparer(v, attendu) >= 0;
            default -> throw new ErreurLql(400, "opérateur inconnu : " + operateur);
        };
        Predicate<Map<String, Object>> ligne = l -> {
            Object v = l.getOrDefault(colonne, "");
            return v instanceof Collection<?> c ? surListe(c, base, attendu, test) : test.test(v);
        };
        return inverse ? ligne.negate() : ligne;
    }

    private Predicate<Object> expressionReguliere(String motif, int options) {
        try {
            Pattern p = Pattern.compile(motif, options);  // NOSONAR S2631 S5852 : motif de l'utilisateur de Livestatus, borné par une échéance (classe Borne)
            // échéance commune à toutes les lignes de la requête
            long echeance = System.nanoTime() + limites.dureeRegexMax().toNanos();
            return v -> p.matcher(new Borne(String.valueOf(v), echeance)).find();
        } catch (PatternSyntaxException e) {
            throw new ErreurLql(400, "expression invalide : " + motif, e);
        }
    }

    /** Sur une liste : « >= » contient, « < » ne contient pas, « = » sans valeur teste le vide. */
    private boolean surListe(Collection<?> liste, String operateur, String attendu, Predicate<Object> test) {
        return switch (operateur) {
            case "~", "~~", "=~" -> liste.stream().anyMatch(test);
            case ">=" -> liste.stream().anyMatch(e -> comparer(e, attendu) == 0);
            case "<" -> liste.stream().noneMatch(e -> comparer(e, attendu) == 0);
            case "=" -> {
                if (!attendu.isEmpty()) {
                    throw new ErreurLql(400, "égalité à une valeur impossible sur une liste : " + attendu);
                }
                yield liste.isEmpty();
            }
            default -> throw new ErreurLql(400, "opérateur non pris en charge sur une liste : " + operateur);
        };
    }

    /** Interrompt une expression régulière trop coûteuse : chaque lecture de caractère vérifie l'échéance. */
    private record Borne(String texte, long echeance) implements CharSequence {
        @Override
        public int length() {
            return texte.length();
        }

        @Override
        public char charAt(int i) {
            if (System.nanoTime() - echeance > 0) {
                throw new ErreurLql(400, "expression trop coûteuse");
            }
            return texte.charAt(i);
        }

        @Override
        public CharSequence subSequence(int debut, int fin) {
            return new Borne(texte.substring(debut, fin), echeance);
        }

        @Override
        public String toString() {
            return texte;
        }
    }

    private int comparer(Object valeur, String attendu) {
        if (valeur instanceof Number n) {
            try {
                return Double.compare(n.doubleValue(), Double.parseDouble(attendu));
            } catch (NumberFormatException e) {
                throw new ErreurLql(400, "nombre attendu : " + attendu);
            }
        }
        return String.valueOf(valeur).compareTo(attendu);
    }

    private void combiner(List<Predicate<Map<String, Object>>> pile, int n, boolean et) {
        var membres = new ArrayList<Predicate<Map<String, Object>>>();
        for (int i = 0; i < n; i++) {
            membres.add(depiler(pile, et ? AND : "Or"));
        }
        pile.add(et ? l -> membres.stream().allMatch(f -> f.test(l))
                : l -> membres.stream().anyMatch(f -> f.test(l)));
    }

    private void combinerStats(List<Stat> stats, int n, boolean et) {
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

    private Predicate<Map<String, Object>> depiler(List<Predicate<Map<String, Object>>> pile, String entete) {
        if (pile.isEmpty()) {
            throw new ErreurLql(400, "pas assez de filtres pour " + entete);
        }
        return pile.removeLast();
    }

    private int entier(String entete, String valeur) {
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
