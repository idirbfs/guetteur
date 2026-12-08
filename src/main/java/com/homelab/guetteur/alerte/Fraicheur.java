package com.homelab.guetteur.alerte;

import com.homelab.guetteur.execution.Planificateur;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Un objet à fraîcheur contrôlée sans résultat récent est contrôlé de force. */
public class Fraicheur {

    private final LongSupplier horloge;
    private final long demarrage;
    private final Planificateur planificateur;
    private final List<Donnees.Surveille> surveilles;
    private final Map<Donnees.Surveille, Long> dernieresRelances = new HashMap<>();

    public Fraicheur(Donnees donnees, Planificateur planificateur, LongSupplier horloge) {
        this.horloge = horloge;
        this.demarrage = horloge.getAsLong();
        this.planificateur = planificateur;
        this.surveilles = donnees.surveilles().stream().filter(s -> s.definition().options().fraicheur()).toList();
    }

    public void verifier() {
        long maintenant = horloge.getAsLong();
        for (var cible : surveilles) {
            var d = cible.definition();
            long seuil = d.options().seuilFraicheur().toSeconds();
            if (seuil == 0) {
                seuil = d.intervalle().toSeconds() + 15;
            }
            long dernier = Math.max(((Number) cible.ligne().get("last_check")).longValue(), demarrage);
            dernier = Math.max(dernier, dernieresRelances.getOrDefault(cible, 0L));
            if (maintenant - dernier > seuil) {
                dernieresRelances.put(cible, maintenant);
                planificateur.relancer(cible, maintenant, true);
            }
        }
    }
}
