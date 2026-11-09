package com.homelab.app.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Résumé champ par champ des modifications d'une entité pour le journal d'audit (« champ ancien → nouveau »).
 * Public : aussi utilisé par la publication de conception ({@code scheduler.ChangementsDePublication}).
 */
public final class AuditDiff {

    private final List<String> changements = new ArrayList<>();

    /** Note le champ s'il a réellement changé. */
    public AuditDiff champ(String nom, Object ancien, Object nouveau) {
        if (!Objects.equals(ancien, nouveau)) {
            changements.add(nom + " " + ancien + " → " + nouveau);
        }
        return this;
    }

    /** Note « libellé » (ex. « taskPayload modifié ») si la valeur a changé, sans jamais écrire les valeurs. */
    public AuditDiff champMasque(String libelle, Object ancien, Object nouveau) {
        if (!Objects.equals(ancien, nouveau)) {
            changements.add(libelle);
        }
        return this;
    }

    /** Vrai si aucun champ n'a changé. */
    public boolean estVide() {
        return changements.isEmpty();
    }

    public String resume() {
        return changements.isEmpty() ? "aucun changement" : String.join(", ", changements);
    }
}
