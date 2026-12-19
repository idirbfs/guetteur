package com.homelab.guetteur.livestatus;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ligne d'hôte ou de service. Seules les valeurs renseignées sont stockées, le reste vient des défauts partagés.
 * Les colonnes {@code host_*} d'un service lisent son hôte ; les compteurs d'un hôte lisent ses services.
 */
public final class Ligne extends AbstractMap<String, Object> {

    private final Map<String, Object> defauts;
    private final Ligne hote;
    private final List<Ligne> services;
    private final Ligne service;
    private volatile Map<String, Object> valeurs;
    private volatile boolean modifiee;
    /** Distinct du moniteur de la ligne, que Traitement tient pendant qu'il appelle ses observateurs. */
    private final Object ecriture = new Object();

    Ligne(Map<String, Object> defauts, Map<String, Object> valeurs, Ligne hote, List<Ligne> services) {
        this(defauts, valeurs, hote, services, null);
    }

    Ligne(Map<String, Object> defauts, Map<String, Object> valeurs, Ligne hote, List<Ligne> services, Ligne service) {
        this.service = service;
        this.defauts = defauts;
        this.valeurs = new HashMap<>(valeurs);
        this.hote = hote;
        this.services = services;
    }

    /** Remplace d'un bloc : un lecteur voit l'ancien état ou le nouveau, jamais un mélange. */
    public void maj(Map<String, Object> changements) {
        synchronized (ecriture) {
            var suivant = new HashMap<>(valeurs);
            suivant.putAll(changements);
            valeurs = suivant;
            modifiee = true;
        }
    }

    /** Pour la sauvegarde : vrai si la ligne a changé depuis le dernier appel. */
    public boolean prendreModification() {
        synchronized (ecriture) {
            boolean avant = modifiee;
            modifiee = false;
            return avant;
        }
    }

    public void marquer() {
        synchronized (ecriture) {
            modifiee = true;
        }
    }

    /** Rendu par {@link #deLObjetLie} quand la colonne ne vient ni d'une valeur propre ni de l'hôte ou du service lié. */
    private static final Object AUCUNE = new Object();

    @Override
    public Object get(Object cle) {
        if (!(cle instanceof String colonne)) {
            return null;
        }
        if (!defauts.containsKey(colonne)) {
            return prefixee(colonne);
        }
        if (hote != null || service != null) {
            Object lue = deLObjetLie(colonne);
            if (lue != AUCUNE) {
                return lue;
            }
        }
        if (services != null && colonne.startsWith("num_services")) {
            return compter(colonne);
        }
        Object valeur = valeurs.get(colonne);
        return valeur != null ? valeur : defauts.get(colonne);
    }

    /** Colonne inconnue : préfixe de sa propre table, que seules les lignes d'hôte et de service acceptent. */
    private Object prefixee(String colonne) {
        String prefixe = services != null ? "host_" : defauts.containsKey("description") ? "service_" : null;
        return prefixe != null && colonne.startsWith(prefixe) ? get(colonne.substring(prefixe.length())) : null;
    }

    /** Une valeur propre l'emporte (le journal garde les noms d'objets qui n'existent plus), puis l'hôte ou le service lié. */
    private Object deLObjetLie(String colonne) {
        Object propre = valeurs.get(colonne);
        if (propre != null) {
            return propre;
        }
        String nom = colonne.startsWith("current_") ? colonne.substring(8) : colonne;
        if (hote != null && nom.startsWith("host_")) {
            return hote.get(nom.substring(5));
        }
        if (service != null && nom.startsWith("service_")) {
            return service.get(nom.substring(8));
        }
        return AUCUNE;
    }

    private int compter(String colonne) {
        int etat = switch (colonne) {
            case "num_services_ok" -> 0;
            case "num_services_warn" -> 1;
            case "num_services_crit" -> 2;
            case "num_services_unknown" -> 3;
            default -> -1;
        };
        boolean attente = "num_services_pending".equals(colonne);
        if ("num_services".equals(colonne)) {
            return services.size();
        }
        int n = 0;
        for (Ligne service : services) {
            boolean connu = Integer.valueOf(1).equals(service.get("has_been_checked"));
            if (attente ? !connu : connu && Integer.valueOf(etat).equals(service.get("state"))) {
                n++;
            }
        }
        return n;
    }

    @Override
    public boolean containsKey(Object cle) {
        return defauts.containsKey(cle);
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<String, Object>> iterator() {
                return defauts.keySet().stream()
                        .map(c -> (Entry<String, Object>) new SimpleImmutableEntry<>(c, Ligne.this.get(c))).iterator();
            }

            @Override
            public int size() {
                return defauts.size();
            }
        };
    }
}
