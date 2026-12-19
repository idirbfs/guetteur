package com.homelab.guetteur.alerte;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** Détection d'oscillation de Nagios : changements pondérés sur les 21 derniers états. */
public class Oscillations implements Traitement.Observateur {
    private static final String IS_FLAPPING = "is_flapping";


    private static final int HISTORIQUE = 21;

    private final Donnees donnees;
    private final BiConsumer<Donnees.Surveille, String> annonce;
    private final Map<Donnees.Surveille, ArrayDeque<Integer>> historiques = new ConcurrentHashMap<>();

    public Oscillations(Donnees donnees, BiConsumer<Donnees.Surveille, String> annonce) {
        this.donnees = donnees;
        this.annonce = annonce;
        // l'historique n'est pas sauvegardé : garder l'oscillation restaurée rendrait l'objet muet 21 contrôles
        calmer(donnees.surveilles());
        // répartition dynamique : un hôte arrivé d'un autre réplica n'a pas d'historique ici non plus
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(java.util.List<Donnees.Surveille> objets) {
                calmer(objets);
            }

            @Override
            public void retires(java.util.List<Donnees.Surveille> objets) {
                historiques.keySet().removeAll(objets);
            }
        });
    }

    private static void calmer(java.util.List<Donnees.Surveille> objets) {
        objets.stream().filter(s -> Integer.valueOf(1).equals(s.ligne().get(IS_FLAPPING)))
                .forEach(s -> s.ligne().maj(Map.of(IS_FLAPPING, 0)));
    }

    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition t) {
        // appelé sous le verrou de la ligne : l'historique d'un objet n'a qu'un écrivain
        var historique = historiques.computeIfAbsent(cible, c -> new ArrayDeque<>(HISTORIQUE));
        if (historique.size() == HISTORIQUE) {
            historique.removeFirst();
        }
        historique.addLast(t.etat());
        double pourcentage = pourcentage(historique);
        var ligne = cible.ligne();
        var options = cible.definition().options();
        boolean actif = Integer.valueOf(1).equals(ligne.get("flap_detection_enabled"))
                && Integer.valueOf(1).equals(donnees.statut().get("enable_flap_detection"));
        boolean avant = Integer.valueOf(1).equals(ligne.get(IS_FLAPPING));
        boolean apres = actif && (avant ? pourcentage >= options.seuilBas() : pourcentage >= options.seuilHaut());
        ligne.maj(Map.of("percent_state_change", pourcentage, IS_FLAPPING, apres ? 1 : 0));
        if (apres != avant) {
            annonce.accept(cible, apres ? "FLAPPINGSTART" : "FLAPPINGSTOP");
        }
    }

    /** Les changements récents pèsent plus (0,75 à 1,25). Rien avant que l'historique soit plein. */
    private static double pourcentage(ArrayDeque<Integer> historique) {
        if (historique.size() < HISTORIQUE) {
            return 0;
        }
        double somme = 0;
        Integer precedent = null;
        int rang = 0;
        for (Integer etat : historique) {
            if (precedent != null && !precedent.equals(etat)) {
                somme += 0.75 + (rang - 1) * 0.5 / (HISTORIQUE - 2);
            }
            precedent = etat;
            rang++;
        }
        return somme * 100 / (HISTORIQUE - 1);
    }
}
