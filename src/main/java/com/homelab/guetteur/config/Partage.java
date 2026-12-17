package com.homelab.guetteur.config;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Partage des hôtes entre plusieurs instances de Guetteur. Chaque instance charge toute la configuration, puis ne garde que
 * ses hôtes (et leurs services) : {@link #restreindre}. Un hôte appartient au réplica de sa variable {@code _REPLICA} (de 0
 * à {@code total - 1}, héritable par {@code use}), sinon au réplica {@code hash(nom) % total}.
 */
public final class Partage {

    private static final String ETIQUETTE = "REPLICA";

    private Partage() {
    }

    /** Réplica propriétaire d'un hôte. */
    public static int proprietaire(Configuration.Supervise hote, int total) {
        if (total <= 1) {
            return 0;
        }
        String valeur = hote.options().variables().get(ETIQUETTE);
        if (valeur == null) {
            return Math.floorMod(hote.hote().toLowerCase(Locale.ROOT).hashCode(), total);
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

    /** Refuse un découpage incohérent. Sans effet pour un seul réplica. */
    public static void verifier(Configuration c, int total) {
        if (total <= 1) {
            return;
        }
        var proprietaires = proprietaires(c, total);
        for (var service : c.services()) {
            if (service.options().variables().containsKey(ETIQUETTE)) {
                throw new ErreurConfiguration("service " + service.hote() + "/" + service.service()
                        + " : poser _REPLICA sur l'hôte");
            }
        }
        for (var hote : c.hotes()) {
            for (String parent : hote.options().parents()) {
                croiser(proprietaires, "hôte " + hote.hote() + " et son parent " + parent, hote.hote(), parent);
            }
        }
        for (var d : c.dependances()) {
            croiser(proprietaires, "dépendance " + d.maitre().strip() + " -> " + d.dependant().strip(),
                    nomHote(d.maitre()), nomHote(d.dependant()));
        }
    }

    /** Ne garde que les hôtes, services, groupes, escalades et dépendances du réplica {@code indice}. */
    public static Configuration restreindre(Configuration c, int indice, int total) {
        if (total <= 1) {
            return c;
        }
        verifier(c, total);
        var proprietaires = proprietaires(c, total);
        return restreindre(c, hote -> proprietaires.getOrDefault(hote, -1) == indice);
    }

    /**
     * Ne garde que les hôtes qui satisfont {@code local}, avec leurs services, groupes, escalades et dépendances.
     * Répartition dynamique : le propriétaire vient de l'affectation publiée, pas d'un calcul local.
     */
    public static Configuration restreindre(Configuration c, Predicate<String> local) {
        var hotes = c.hotes().stream().filter(h -> local.test(h.hote())).toList();
        var services = c.services().stream().filter(s -> local.test(s.hote())).toList();
        var escalades = c.escalades().stream().filter(e -> local.test(e.hote())).toList();
        var dependances = c.dependances().stream()
                .filter(d -> local.test(nomHote(d.maitre())) && local.test(nomHote(d.dependant()))).toList();
        return new Configuration(hotes, services, groupes(c.groupesHotes(), local, false),
                groupes(c.groupesServices(), local, true), c.contacts(), c.groupesContacts(), c.periodes(),
                c.commandes(), c.ressources(), escalades, dependances);
    }

    /** {@code auto} : l'ordinal à la fin du nom d'hôte du pod (« guetteur-1 » donne 1). */
    public static int indice(String reglage, String nomHote, int total) {
        int indice;
        try {
            if (reglage.equals("auto")) {
                indice = Integer.parseInt(nomHote.substring(nomHote.lastIndexOf('-') + 1));
            } else {
                indice = Integer.parseInt(reglage.strip());
            }
        } catch (NumberFormatException e) {
            throw new ErreurConfiguration("guetteur.partage.indice = « " + reglage + " » : aucun ordinal lisible dans le nom d'hôte « "
                    + nomHote + " »");
        }
        if (indice < 0 || indice >= total) {
            throw new ErreurConfiguration("guetteur.partage.indice " + indice + " hors de 0 à " + (total - 1)
                    + " (nom d'hôte « " + nomHote + " », total " + total + ")");
        }
        return indice;
    }

    /** Un seul réplica : la clé d'origine ; sinon une clé par indice, pour que chacun ne touche qu'à ses états. */
    public static String cleRedis(String cle, int total, int indice) {
        return total <= 1 ? cle : cle + ":" + indice;
    }

    private static Map<String, Integer> proprietaires(Configuration c, int total) {
        var proprietaires = new HashMap<String, Integer>();
        c.hotes().forEach(h -> proprietaires.put(h.hote(), proprietaire(h, total)));
        return proprietaires;
    }

    private static void croiser(Map<String, Integer> proprietaires, String objets, String a, String b) {
        Integer pa = proprietaires.get(a);
        Integer pb = proprietaires.get(b);
        if (pa != null && pb != null && !pa.equals(pb)) {
            throw new ErreurConfiguration(objets + " : réplicas " + pa + " et " + pb
                    + " ; poser la même variable _REPLICA sur les deux hôtes");
        }
    }

    private static String nomHote(String objet) {
        int coupure = objet.indexOf('\n');
        return coupure < 0 ? objet : objet.substring(0, coupure);
    }

    private static Map<String, Configuration.Groupe> groupes(Map<String, Configuration.Groupe> groupes,
            Predicate<String> local, boolean services) {
        var gardes = new LinkedHashMap<String, Configuration.Groupe>();
        groupes.forEach((nom, g) -> {
            List<String> membres = g.membres().stream().filter(m -> local.test(services ? nomHote(m) : m)).toList();
            gardes.put(nom, new Configuration.Groupe(g.nom(), g.alias(), membres));
        });
        return gardes;
    }
}
