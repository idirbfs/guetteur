package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Table;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Executeur {

    private Executeur() {
    }

    public static Resultat executer(Requete requete, Table table) {
        // comme Livestatus : « host_name » désigne « name » dans la table hosts
        String prefixe = switch (table.nom()) {
            case "hosts" -> "host_";
            case "services" -> "service_";
            default -> null;
        };
        for (String colonne : requete.colonnesCitees()) {
            if (!table.colonnes().contains(colonne) && !(prefixe != null && colonne.startsWith(prefixe)
                    && table.colonnes().contains(colonne.substring(prefixe.length())))) {
                throw new ErreurLql(400, "colonne inconnue : " + table.nom() + "." + colonne);
            }
        }
        var retenues = new ArrayList<>(table.lignes().stream().filter(requete.filtre()).toList());
        if (!requete.stats().isEmpty()) {
            return statistiques(requete, retenues);
        }
        trier(retenues, requete.entetes().get("Sort"));
        var colonnes = requete.colonnes().isEmpty() ? List.copyOf(table.colonnes()) : requete.colonnes();
        var lignes = retenues.stream()
                .skip(Long.parseLong(requete.entetes().getOrDefault("Offset", "0")))
                .limit(Long.parseLong(requete.entetes().getOrDefault("Limit", String.valueOf(Long.MAX_VALUE))))
                .map(l -> colonnes.stream().map(l::get).toList())
                .toList();
        return new Resultat(colonnes, lignes, retenues.size());
    }

    private static void trier(List<Map<String, Object>> lignes, String tris) {
        if (tris == null) {
            return;
        }
        Comparator<Map<String, Object>> ordre = (a, b) -> 0;
        for (String tri : tris.split("\n")) {
            String[] mots = tri.split("\\s+");
            Comparator<Map<String, Object>> c = (a, b) -> comparer(a.get(mots[0]), b.get(mots[0]));
            ordre = ordre.thenComparing(mots.length > 1 && mots[1].equalsIgnoreCase("desc") ? c.reversed() : c);
        }
        lignes.sort(ordre);
    }

    private static int comparer(Object a, Object b) {
        return a instanceof Number x && b instanceof Number y ? Double.compare(x.doubleValue(), y.doubleValue())
                : String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static Resultat statistiques(Requete requete, List<Map<String, Object>> retenues) {
        var groupes = new LinkedHashMap<List<Object>, List<Map<String, Object>>>();
        if (requete.colonnes().isEmpty()) {
            groupes.put(List.of(), retenues);
        } else {
            for (var ligne : retenues) {
                groupes.computeIfAbsent(requete.colonnes().stream().map(ligne::get).toList(), c -> new ArrayList<>())
                        .add(ligne);
            }
        }
        var resultat = new ArrayList<List<Object>>();
        groupes.forEach((cle, lignes) -> {
            var valeurs = new ArrayList<>(cle);
            requete.stats().forEach(s -> valeurs.add(calculer(s, lignes)));
            resultat.add(valeurs);
        });
        var colonnes = new ArrayList<>(requete.colonnes());
        for (int i = 1; i <= requete.stats().size(); i++) {
            colonnes.add("stats_" + i);
        }
        return new Resultat(colonnes, resultat, resultat.size());
    }

    private static Object calculer(Stat stat, List<Map<String, Object>> lignes) {
        if (stat.agregat() == null) {
            return (int) lignes.stream().filter(stat.filtre()).count();
        }
        var valeurs = lignes.stream().mapToDouble(l -> ((Number) l.get(stat.colonne())).doubleValue())
                .summaryStatistics();
        if (valeurs.getCount() == 0) {
            return 0.0;
        }
        return switch (stat.agregat()) {
            case "sum" -> valeurs.getSum();
            case "min" -> valeurs.getMin();
            case "max" -> valeurs.getMax();
            default -> valeurs.getAverage();
        };
    }
}
