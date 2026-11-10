package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Iterator;
import java.util.Set;

/**
 * Payload d'un job de type SUB_CHAIN : la chaîne à lancer et le décalage de sa date de production.
 * <pre>
 * {"chainId": 12, "offsetDays": 0}
 * {"chain": "chargement", "application": "DWH", "offsetDays": -1}
 * </pre>
 * Soit {@code chainId}, soit {@code chain} (nom) avec {@code application} (code, défaut : application du job).
 * Tout champ inconnu est refusé. Pas de variables {@code {{NOM}}} : la cible doit être connue statiquement
 * pour détecter les cycles.
 *
 * @param offsetDays décalage appliqué à la date de production de la production parente (défaut 0)
 */
public record SousChaineCible(Long chainId, String chain, String application, int offsetDays) {

    /** Borne du décalage de date, en jours. */
    public static final int DECALAGE_MAX = 366;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CHAMPS = Set.of("chainId", "chain", "application", "offsetDays");

    /** @throws SousChaineInvalide si le payload n'est pas conforme */
    public static SousChaineCible analyser(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new SousChaineInvalide("Le payload d'un job SUB_CHAIN est obligatoire"
                    + " (ex. {\"chainId\": 12} ou {\"chain\": \"nom\", \"application\": \"CODE\"})");
        }
        JsonNode racine;
        try {
            racine = JSON.readTree(payload);
        } catch (Exception e) {
            throw new SousChaineInvalide("Payload SUB_CHAIN invalide (JSON attendu) : " + e.getMessage());
        }
        if (racine == null || !racine.isObject()) {
            throw new SousChaineInvalide("Payload SUB_CHAIN invalide : un objet JSON est attendu");
        }
        for (Iterator<String> noms = racine.fieldNames(); noms.hasNext(); ) {
            String nom = noms.next();
            if (!CHAMPS.contains(nom)) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : champ inconnu « " + nom
                        + " » (champs admis : chainId, chain, application, offsetDays)");
            }
        }
        boolean parId = racine.has("chainId");
        boolean parNom = racine.has("chain");
        if (parId && parNom) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : chainId ou chain, pas les deux");
        }
        if (!parId && !parNom) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : la chaîne cible est obligatoire"
                    + " (chainId, ou chain avec application)");
        }
        Long chainId = null;
        String chain = null;
        String application = null;
        if (parId) {
            JsonNode n = racine.get("chainId");
            if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() <= 0) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : chainId doit être un entier positif");
            }
            chainId = n.asLong();
            if (racine.has("application")) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : application n'a de sens qu'avec chain (nom)");
            }
        } else {
            chain = texte(racine, "chain");
            if (racine.has("application")) {
                application = texte(racine, "application");
            }
        }
        int decalage = 0;
        if (racine.has("offsetDays")) {
            JsonNode n = racine.get("offsetDays");
            if (!n.isIntegralNumber() || !n.canConvertToInt()
                    || Math.abs(n.asInt()) > DECALAGE_MAX) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : offsetDays doit être un entier entre -"
                        + DECALAGE_MAX + " et " + DECALAGE_MAX);
            }
            decalage = n.asInt();
        }
        return new SousChaineCible(chainId, chain, application, decalage);
    }

    private static String texte(JsonNode racine, String champ) {
        JsonNode n = racine.get(champ);
        if (!n.isTextual() || n.asText().isBlank()) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " doit être un texte non vide");
        }
        return n.asText().trim();
    }
}
