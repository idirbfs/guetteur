package com.homelab.app.scheduler;

import com.homelab.app.web.ConflictException;

/**
 * Geste d'un opérateur sur un run ou une production (écran Exploitation, #265) : auteur, motif facultatif (≤ 500 caractères,
 * écrit dans l'audit) et statut attendu facultatif. Avec un statut attendu, le geste n'a d'effet que si le run (ou la
 * production) est encore dans ce statut au moment de l'action, sinon 409 {@code ETAT_CHANGE} et rien n'est modifié.
 */
public record Geste(String who, String motif, String statutAttendu) {

    public static Geste de(String who) {
        return new Geste(who, null, null);
    }

    /** 409 {@code ETAT_CHANGE} si un statut est attendu et diffère du statut lu. */
    public void verifier(Enum<?> statut, String objet) {
        if (statutAttendu != null && (statut == null || !statutAttendu.equals(statut.name()))) {
            throw ConflictException.etatChange(objet + " est au statut " + statut + " et non plus " + statutAttendu
                    + " : relire son état");
        }
    }

    public boolean strict() {
        return statutAttendu != null;
    }

    /** Détails d'audit complétés du motif (jamais de secret : texte saisi par l'opérateur). */
    public String details(String details) {
        if (motif == null) {
            return details;
        }
        return details == null ? "motif : " + motif : details + " ; motif : " + motif;
    }
}
