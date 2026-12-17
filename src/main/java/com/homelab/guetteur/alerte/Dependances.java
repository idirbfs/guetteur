package com.homelab.guetteur.alerte;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Dépendances déclarées et parenté des hôtes. */
public class Dependances {

    private final Donnees donnees;
    private volatile Map<String, List<Configuration.Dependance>> parDependant;

    public Dependances(Donnees donnees) {
        this.donnees = donnees;
        this.parDependant = parDependant(donnees.configuration());
        // répartition dynamique : les dépendances sont celles des hôtes du moment
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void configurationChangee() {
                parDependant = parDependant(donnees.configuration());
            }
        });
    }

    private static Map<String, List<Configuration.Dependance>> parDependant(Configuration configuration) {
        var parDependant = new HashMap<String, List<Configuration.Dependance>>();
        configuration.dependances()
                .forEach(d -> parDependant.computeIfAbsent(d.dependant(), k -> new ArrayList<>()).add(d));
        return parDependant;
    }

    public boolean bloqueControle(Donnees.Surveille cible) {
        return bloque(cible, Configuration.Dependance::bloqueControle);
    }

    public boolean bloqueNotification(Donnees.Surveille cible) {
        return bloque(cible, Configuration.Dependance::bloqueNotification);
    }

    /** Tous les parents connus comme non UP : l'hôte n'est pas « en panne », on ne peut pas l'atteindre. */
    public boolean injoignable(Donnees.Surveille cible) {
        var parents = cible.definition().options().parents();
        return cible.definition().service() == null && !parents.isEmpty() && parents.stream().allMatch(p -> {
            var ligne = donnees.trouver(p, "").orElseThrow().ligne();
            return Integer.valueOf(1).equals(ligne.get("has_been_checked")) && !Integer.valueOf(0).equals(ligne.get("state"));
        });
    }

    private boolean bloque(Donnees.Surveille cible,
            Function<Configuration.Dependance, Set<Character>> criteres) {
        var d = cible.definition();
        var liste = parDependant.get(d.hote() + "\n" + (d.service() == null ? "" : d.service()));
        return liste != null && liste.stream().anyMatch(dependance -> {
            String[] maitre = dependance.maitre().split("\n", 2);
            return donnees.trouver(maitre[0], maitre[1])
                    .map(m -> criteres.apply(dependance).contains(lettre(m))).orElse(false);
        });
    }

    private static char lettre(Donnees.Surveille maitre) {
        var ligne = maitre.ligne();
        if (!Integer.valueOf(1).equals(ligne.get("has_been_checked"))) {
            return 'p';
        }
        int etat = ((Number) ligne.get("state")).intValue();
        if (maitre.definition().service() == null) {
            return etat == 0 ? 'o' : etat == 1 ? 'd' : 'u';
        }
        return "owcu".charAt(etat);
    }
}
