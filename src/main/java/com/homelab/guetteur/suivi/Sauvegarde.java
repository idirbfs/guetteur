package com.homelab.guetteur.suivi;

import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.livestatus.Ligne;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Copie des états hors du processus, relue au démarrage. shortcut: la mémoire fait foi et la copie a jusqu'à une
 * seconde de retard ; à remplacer par des transitions atomiques quand plusieurs instances partageront les états.
 */
public class Sauvegarde implements AutoCloseable {

    public interface Magasin {
        Map<String, String> lire();

        /** Seulement ces clés ; le défaut lit tout et trie, à surcharger quand le magasin sait demander moins. */
        default Map<String, String> lire(Collection<String> cles) {
            var voulues = new java.util.HashSet<>(cles);
            var tout = new HashMap<>(lire());
            tout.keySet().retainAll(voulues);
            return tout;
        }

        void ecrire(Map<String, String> valeurs);

        void supprimer(Collection<String> cles);
    }

    private static final Logger LOG = LoggerFactory.getLogger(Sauvegarde.class);
    private static final String STATUT = "\u0001statut";
    /** Ce que les contrôles et les alertes produisent. */
    private static final List<String> ETAT = List.of("state", "state_type", "current_attempt", "has_been_checked",
            "plugin_output", "long_plugin_output", "perf_data", "execution_time", "latency", "last_check", "last_state",
            "last_state_change", "last_hard_state", "last_hard_state_change", "hard_state",
            "current_notification_number", "last_notification", "is_flapping", "percent_state_change", "next_check");
    /** Ce qu'un opérateur peut basculer : gardé seulement s'il diffère de la configuration, qui sinon l'emporte. */
    private static final List<String> INTERRUPTEURS = List.of("notifications_enabled", "active_checks_enabled",
            "accept_passive_checks", "flap_detection_enabled");
    private static final List<String> GENERAUX = List.of("enable_notifications", "enable_flap_detection",
            "execute_service_checks", "execute_host_checks");

    private final Magasin magasin;
    private final Donnees donnees;
    private final String statut;
    private final boolean partage;
    private final Map<String, Ligne> lignes = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> configures = new HashMap<>();

    public Sauvegarde(Magasin magasin, Donnees donnees) {
        this(magasin, donnees, -1);
    }

    /**
     * @param indiceDynamique réplica d'une répartition dynamique, ou -1. Tous les réplicas écrivent dans le même magasin,
     *        où chaque hôte garde son état quand il change de réplica : un objet inconnu est alors celui d'un autre
     *        réplica, qu'on ne supprime pas, et les réglages généraux (notifications, contrôles) sont à chaque réplica.
     */
    public Sauvegarde(Magasin magasin, Donnees donnees, int indiceDynamique) {
        this.magasin = magasin;
        this.donnees = donnees;
        this.partage = indiceDynamique >= 0;
        this.statut = partage ? STATUT + ":" + indiceDynamique : STATUT;
        for (var s : donnees.surveilles()) {
            inscrire(s);
        }
        lignes.put(statut, donnees.statut());
        configures.put(statut, valeurs(donnees.statut(), GENERAUX));
        restaurer();
    }

    private static String cle(Donnees.Surveille s) {
        return s.definition().hote() + "\n" + (s.definition().service() == null ? "" : s.definition().service());
    }

    private void inscrire(Donnees.Surveille s) {
        lignes.put(cle(s), s.ligne());
        configures.put(cle(s), valeurs(s.ligne(), INTERRUPTEURS));
    }

    /**
     * Répartition dynamique : des hôtes arrivent d'un autre réplica. Leur état est relu dans le magasin, où l'ancien
     * propriétaire l'a écrit en les quittant.
     */
    public synchronized void ajouter(Collection<Donnees.Surveille> objets) {
        for (var s : objets) {
            inscrire(s);
        }
        var cles = objets.stream().map(Sauvegarde::cle).toList();
        magasin.lire(cles).forEach((cle, json) -> {
            var ligne = lignes.get(cle);
            if (ligne != null) {
                ligne.maj(JsonMapper.shared().readValue(json, new TypeReference<Map<String, Object>>() { }));
            }
        });
        objets.forEach(s -> s.ligne().prendreModification());
    }

    /**
     * Répartition dynamique : des hôtes partent. Leur dernier état est écrit avant, pour que le nouveau propriétaire le lise ;
     * rien n'est supprimé du magasin.
     */
    public synchronized void retirer(Collection<Donnees.Surveille> objets) {
        // marqués : l'écriture ne reprend que les lignes modifiées, et le nouveau propriétaire doit tout relire à jour
        objets.forEach(s -> s.ligne().marquer());
        ecrire();
        objets.forEach(s -> {
            lignes.remove(cle(s));
            configures.remove(cle(s));
        });
    }

    private void restaurer() {
        var inconnues = new ArrayList<String>();
        magasin.lire().forEach((cle, json) -> {
            var ligne = lignes.get(cle);
            if (ligne == null) {
                inconnues.add(cle);
            } else {
                ligne.maj(JsonMapper.shared().readValue(json, new TypeReference<Map<String, Object>>() { }));
            }
        });
        if (!inconnues.isEmpty() && !partage) {
            magasin.supprimer(inconnues);
        }
        lignes.values().forEach(Ligne::prendreModification);
    }

    /** Écrit les objets modifiés depuis le dernier appel. */
    public synchronized void ecrire() {
        var modifiees = new LinkedHashMap<String, String>();
        lignes.forEach((cle, ligne) -> {
            if (ligne.prendreModification()) {
                var valeurs = cle.equals(statut) ? new LinkedHashMap<String, Object>() : valeurs(ligne, ETAT);
                valeurs(ligne, cle.equals(statut) ? GENERAUX : INTERRUPTEURS).forEach((colonne, valeur) -> {
                    if (!valeur.equals(configures.get(cle).get(colonne))) {
                        valeurs.put(colonne, valeur);
                    }
                });
                modifiees.put(cle, JsonMapper.shared().writeValueAsString(valeurs));
            }
        });
        if (modifiees.isEmpty()) {
            return;
        }
        try {
            magasin.ecrire(modifiees);
        } catch (RuntimeException e) {
            modifiees.keySet().forEach(cle -> lignes.get(cle).marquer());
            LOG.error("Sauvegarde des états impossible, nouvel essai au prochain passage", e);
        }
    }

    private static Map<String, Object> valeurs(Ligne ligne, List<String> colonnes) {
        var valeurs = new LinkedHashMap<String, Object>();
        colonnes.forEach(c -> {
            Object v = ligne.get(c);
            if (v != null) {
                valeurs.put(c, v);
            }
        });
        return valeurs;
    }

    @Override
    public void close() {
        ecrire();
        if (magasin instanceof AutoCloseable ferme) {
            try {
                ferme.close();
            } catch (Exception e) {
                LOG.warn("Fermeture du magasin d'états", e);
            }
        }
    }
}
