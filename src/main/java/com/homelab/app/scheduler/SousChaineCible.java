package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * <p>
 * Variables (facultatives, objets {@code {"CIBLE": "SOURCE"}}) : {@code variables} = variables de la fille, copiées depuis
 * des variables du parent à la CRÉATION de la fille (secrets refusés) ; {@code sorties} = sorties de l'étape parente,
 * copiées depuis des variables de la fille à sa fin OK.
 *
 * @param offsetDays décalage appliqué à la date de production de la production parente (défaut 0)
 * @param variables  variable de la fille -> variable du parent dont elle reçoit la valeur
 * @param sorties    sortie de l'étape parente -> variable de la fille dont elle reçoit la valeur
 */
public record SousChaineCible(Long chainId, String chain, String application, int offsetDays,
                              Map<String, String> variables, Map<String, String> sorties) {

    /** Nombre maximal de variables transmises, dans chaque sens. */
    public static final int VARIABLES_MAX = 20;

    public SousChaineCible(Long chainId, String chain, String application, int offsetDays) {
        this(chainId, chain, application, offsetDays, Map.of(), Map.of());
    }

    /** Borne du décalage de date, en jours. */
    public static final int DECALAGE_MAX = 366;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CHAMPS = Set.of("chainId", "chain", "application", "offsetDays", "variables", "sorties");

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
                        + " » (champs admis : chainId, chain, application, offsetDays, variables, sorties)");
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
        return new SousChaineCible(chainId, chain, application, decalage, correspondances(racine, "variables"),
                correspondances(racine, "sorties"));
    }

    /** Objet {@code {"CIBLE": "SOURCE"}} : noms de variables valides et non réservés (cible), au plus 20 paires. */
    private static Map<String, String> correspondances(JsonNode racine, String champ) {
        Map<String, String> r = new LinkedHashMap<>();
        if (!racine.has(champ)) {
            return r;
        }
        JsonNode n = racine.get(champ);
        if (!n.isObject()) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " doit être un objet {\"CIBLE\": \"SOURCE\"}");
        }
        if (n.size() > VARIABLES_MAX) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " : au plus " + VARIABLES_MAX + " variables");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String probleme = VariableService.problemeDeNom(e.getKey());
            if (probleme != null) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " : " + probleme);
            }
            if (!e.getValue().isTextual() || !VariableService.NAME_PATTERN.matcher(e.getValue().asText()).matches()) {
                throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " : la source de « " + e.getKey()
                        + " » doit être un nom de variable valide");
            }
            r.put(e.getKey(), e.getValue().asText());
        }
        return r;
    }

    private static String texte(JsonNode racine, String champ) {
        JsonNode n = racine.get(champ);
        if (!n.isTextual() || n.asText().isBlank()) {
            throw new SousChaineInvalide("Payload SUB_CHAIN : " + champ + " doit être un texte non vide");
        }
        return n.asText().trim();
    }
}
