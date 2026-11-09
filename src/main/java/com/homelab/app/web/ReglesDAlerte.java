package com.homelab.app.web;

import com.homelab.app.domain.AlertRule;

import java.math.BigDecimal;
import java.net.URI;

/**
 * Règles de la règle d'alerte d'une chaîne, partagées par l'écran Alertes ({@link AlertRuleController}) et
 * la publication de conception : validation du facteur et du webhook, résumé des changements pour l'audit
 * (l'URL du webhook n'y est jamais écrite, seulement « webhookUrl modifiée »).
 */
public final class ReglesDAlerte {

    static final BigDecimal FACTEUR_MIN = new BigDecimal("1.0");
    static final BigDecimal FACTEUR_MAX = new BigDecimal("100.0");
    static final int URL_MAX = 500;

    private ReglesDAlerte() {
    }

    /**
     * Facteur entre 1.0 et 100.0, au plus une décimale (colonne NUMERIC(4,1)) ; absent = 2.0.
     * Lève IllegalArgumentException (HTTP 400) sinon.
     */
    public static BigDecimal validerFacteur(BigDecimal facteur) {
        if (facteur == null) {
            return AlertRule.FACTEUR_PAR_DEFAUT;
        }
        if (facteur.compareTo(FACTEUR_MIN) < 0 || facteur.compareTo(FACTEUR_MAX) > 0) {
            throw new IllegalArgumentException("Le facteur de dépassement doit être compris entre 1.0 et 100.0");
        }
        if (facteur.stripTrailingZeros().scale() > 1) {
            throw new IllegalArgumentException("Le facteur de dépassement admet au plus une décimale");
        }
        return facteur.setScale(1);
    }

    /**
     * Webhook vide = repli sur le webhook global (nul) ; sinon URL http(s) absolue d'au plus 500 caractères.
     * Lève IllegalArgumentException (HTTP 400) sinon.
     */
    public static String validerWebhook(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String u = url.trim();
        if (u.length() > URL_MAX) {
            throw new IllegalArgumentException("L'URL du webhook dépasse " + URL_MAX + " caractères");
        }
        URI uri;
        try {
            uri = new URI(u);
        } catch (Exception e) {
            throw new IllegalArgumentException("L'URL du webhook est invalide");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("L'URL du webhook doit être une adresse http(s) absolue");
        }
        return u;
    }

    /** État d'une règle pour comparer avant / après ; sans règle : valeurs par défaut de la création. */
    public record Etat(boolean onFailure, boolean onOverrun, BigDecimal overrunFactor, String webhookUrl) {

        public static Etat de(AlertRule r) {
            if (r == null || r.getChainId() == null) {
                return new Etat(false, false, AlertRule.FACTEUR_PAR_DEFAUT, null);
            }
            return new Etat(r.isOnFailure(), r.isOnOverrun(), r.getOverrunFactor(), r.getWebhookUrl());
        }

        /** Champs changés (webhook masqué) ; « aucun changement » sinon. */
        public String differences(Etat apres) {
            return diff(apres).resume();
        }

        /** Vrai si au moins un champ diffère. */
        public boolean differeDe(Etat apres) {
            return !diff(apres).estVide();
        }

        private AuditDiff diff(Etat apres) {
            return new AuditDiff()
                    .champ("onFailure", onFailure, apres.onFailure)
                    .champ("onOverrun", onOverrun, apres.onOverrun)
                    .champ("overrunFactor", overrunFactor, apres.overrunFactor)
                    .champMasque("webhookUrl modifiée", webhookUrl, apres.webhookUrl);
        }
    }
}
