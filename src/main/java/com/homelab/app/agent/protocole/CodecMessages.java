package com.homelab.app.agent.protocole;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homelab.app.agent.protocole.MessageAgent.Acquitte;
import com.homelab.app.agent.protocole.MessageAgent.Arreter;
import com.homelab.app.agent.protocole.MessageAgent.Battement;
import com.homelab.app.agent.protocole.MessageAgent.Bienvenue;
import com.homelab.app.agent.protocole.MessageAgent.Bonjour;
import com.homelab.app.agent.protocole.MessageAgent.Demarre;
import com.homelab.app.agent.protocole.MessageAgent.Fini;
import com.homelab.app.agent.protocole.MessageAgent.Lancer;
import com.homelab.app.agent.protocole.MessageAgent.Recu;
import com.homelab.app.agent.protocole.MessageAgent.Refus;
import com.homelab.app.agent.protocole.MessageAgent.Suspension;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Codec JSON des {@link MessageAgent} (protocole 1). Format partagé avec le projet de l'agent : objet à champ
 * {@code "type"} en tête, puis les champs dans l'ordre fixe de la spécification (sortie déterministe), les
 * valeurs nulles écrites explicitement, les instants en ISO-8601 UTC ({@link Instant#toString()}).
 *
 * <p><b>Lecture</b> : stricte sur la structure, tolérante sur l'évolution.
 * <ul>
 *   <li>Champ inconnu : ignoré (compatibilité ascendante).</li>
 *   <li>Type inconnu, JSON illisible, champ obligatoire absent / nul / vide / de mauvais type : {@link MessageInvalide}.
 *       Aucune coercition (« 0 » n'est pas un entier, un horodatage numérique n'est pas un instant).</li>
 *   <li>Obligatoires : ce sans quoi le serveur ne peut pas agir — les identifiants ({@code lancementId}, {@code runId}),
 *       et par type : BONJOUR {@code nom, version, protocole} ; BIENVENUE {@code runsMax, suspendu, battementSecondes} ;
 *       REFUS {@code raison} ; BATTEMENT {@code runsEnCours} ; LANCER {@code script, timeoutSeconds} ; FINI {@code code} ;
 *       SUSPENSION {@code suspendu}.</li>
 *   <li>Facultatifs (absents ou nuls acceptés) : tous les {@code ts}, BONJOUR {@code java, os, hote}, DEMARRE {@code pid},
 *       FINI {@code finSortie, motif}. Un résultat {@code FINI} n'est jamais refusé pour un détail : un message
 *       invalide n'est pas acquitté et l'agent le renverrait à chaque connexion.</li>
 *   <li>Collections ({@code enCours, resultats, args, variables}) : absentes ou nulles = vides.</li>
 *   <li>Les {@code FINI} imbriqués de {@code resultats} peuvent omettre {@code "type"} ; s'il est présent il vaut
 *       {@code FINI}.</li>
 * </ul>
 *
 * <p>Les messages d'erreur ne contiennent jamais de valeur reçue (un {@code LANCER} porte des secrets) et la cause
 * Jackson n'est pas conservée (elle cite un extrait du texte). Sans état, thread-safe.
 */
public final class CodecMessages {

    /** Message reçu illisible, de type inconnu ou dont un champ obligatoire manque ou est mal typé. */
    public static final class MessageInvalide extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public MessageInvalide(String message) {
            super(message);
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final JsonNodeFactory NOEUDS = JsonNodeFactory.instance;
    private static final int TYPE_MAX_AFFICHE = 40;

    private CodecMessages() {
    }

    // ---------------------------------------------------------------- écriture

    /** Sérialise un message en JSON compact, champs dans l'ordre de la spécification. */
    public static String ecrire(MessageAgent m) {
        Objects.requireNonNull(m, "message");
        try {
            return MAPPER.writeValueAsString(noeud(m));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Sérialisation impossible du message " + m.getClass().getSimpleName(), e);
        }
    }

    private static ObjectNode noeud(MessageAgent m) {
        return switch (m) {
            case Bonjour b -> {
                ObjectNode n = entete("BONJOUR");
                n.put("nom", b.nom());
                n.put("version", b.version());
                n.put("protocole", b.protocole());
                n.put("java", b.java());
                n.put("os", b.os());
                n.put("hote", b.hote());
                instant(n, "ts", b.ts());
                ArrayNode enCours = n.putArray("enCours");
                b.enCours().forEach(enCours::add);
                ArrayNode resultats = n.putArray("resultats");
                b.resultats().forEach(f -> resultats.add(noeud(f)));
                yield n;
            }
            case Bienvenue b -> {
                ObjectNode n = entete("BIENVENUE");
                n.put("runsMax", b.runsMax());
                n.put("suspendu", b.suspendu());
                n.put("battementSecondes", b.battementSecondes());
                yield n;
            }
            case Refus r -> {
                ObjectNode n = entete("REFUS");
                n.put("raison", r.raison());
                yield n;
            }
            case Battement b -> {
                ObjectNode n = entete("BATTEMENT");
                instant(n, "ts", b.ts());
                n.put("runsEnCours", b.runsEnCours());
                yield n;
            }
            case Lancer l -> {
                ObjectNode n = entete("LANCER");
                n.put("lancementId", l.lancementId());
                n.put("runId", l.runId());
                n.put("script", l.script());
                ArrayNode args = n.putArray("args");
                l.args().forEach(args::add);
                ObjectNode variables = n.putObject("variables");
                l.variables().forEach(variables::put);
                n.put("timeoutSeconds", l.timeoutSeconds());
                yield n;
            }
            case Recu r -> identifiant("RECU", r.lancementId());
            case Demarre d -> {
                ObjectNode n = identifiant("DEMARRE", d.lancementId());
                if (d.pid() == null) {
                    n.putNull("pid");
                } else {
                    n.put("pid", d.pid().longValue());
                }
                instant(n, "ts", d.ts());
                yield n;
            }
            case Fini f -> {
                ObjectNode n = identifiant("FINI", f.lancementId());
                n.put("code", f.code());
                instant(n, "ts", f.ts());
                n.put("finSortie", f.finSortie());
                n.put("motif", f.motif() == null ? null : f.motif().name());
                yield n;
            }
            case Acquitte a -> identifiant("ACQUITTE", a.lancementId());
            case Arreter a -> identifiant("ARRETER", a.lancementId());
            case Suspension s -> {
                ObjectNode n = entete("SUSPENSION");
                n.put("suspendu", s.suspendu());
                yield n;
            }
        };
    }

    private static ObjectNode entete(String type) {
        ObjectNode n = NOEUDS.objectNode();
        n.put("type", type);
        return n;
    }

    private static ObjectNode identifiant(String type, String lancementId) {
        ObjectNode n = entete(type);
        n.put("lancementId", lancementId);
        return n;
    }

    private static void instant(ObjectNode n, String champ, Instant ts) {
        n.put(champ, ts == null ? null : ts.toString());
    }

    // ----------------------------------------------------------------- lecture

    /**
     * Lit un message.
     *
     * @throws MessageInvalide JSON illisible, type inconnu, champ obligatoire absent ou mal typé
     */
    public static MessageAgent lire(String json) {
        if (json == null) {
            throw new MessageInvalide("Message absent");
        }
        JsonNode racine;
        try {
            racine = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            // Pas de cause : le message de Jackson cite un extrait du texte, qui peut porter des secrets.
            throw new MessageInvalide("JSON illisible : " + e.getOriginalMessage());
        }
        if (racine == null || !racine.isObject()) {
            throw new MessageInvalide("Le message doit être un objet JSON");
        }
        JsonNode type = racine.get("type");
        if (type == null || !type.isTextual()) {
            throw new MessageInvalide("Champ obligatoire absent ou invalide : type");
        }
        return decoder(type.asText(), racine);
    }

    private static MessageAgent decoder(String type, JsonNode n) {
        Champs c = new Champs(type, n);
        return switch (type) {
            case "BONJOUR" -> new Bonjour(
                    c.texte("nom"), c.texte("version"), c.entier("protocole"),
                    c.texteOuNull("java"), c.texteOuNull("os"), c.texteOuNull("hote"), c.instantOuNull("ts"),
                    c.listeTextes("enCours"), c.resultats("resultats"));
            case "BIENVENUE" -> new Bienvenue(c.entier("runsMax"), c.booleen("suspendu"), c.entier("battementSecondes"));
            case "REFUS" -> new Refus(c.texte("raison"));
            case "BATTEMENT" -> new Battement(c.instantOuNull("ts"), c.entier("runsEnCours"));
            case "LANCER" -> new Lancer(
                    c.texte("lancementId"), c.entierLong("runId"), c.texte("script"),
                    c.listeTextes("args"), c.tableTextes("variables"), c.entier("timeoutSeconds"));
            case "RECU" -> new Recu(c.texte("lancementId"));
            case "DEMARRE" -> new Demarre(c.texte("lancementId"), c.entierLongOuNull("pid"), c.instantOuNull("ts"));
            case "FINI" -> decoderFini(c);
            case "ACQUITTE" -> new Acquitte(c.texte("lancementId"));
            case "ARRETER" -> new Arreter(c.texte("lancementId"));
            case "SUSPENSION" -> new Suspension(c.booleen("suspendu"));
            default -> throw new MessageInvalide("Type de message inconnu : " + afficher(type));
        };
    }

    private static Fini decoderFini(Champs c) {
        return new Fini(c.texte("lancementId"), c.entier("code"), c.instantOuNull("ts"),
                c.texteOuNull("finSortie"), c.motifOuNull("motif"));
    }

    private static String afficher(String type) {
        return type.length() <= TYPE_MAX_AFFICHE ? type : type.substring(0, TYPE_MAX_AFFICHE) + "…";
    }

    /** Accès typé aux champs d'un objet JSON ; toute erreur nomme le type et le champ, jamais la valeur. */
    private record Champs(String type, JsonNode noeud) {

        private MessageInvalide absent(String champ) {
            return new MessageInvalide(type + " : champ obligatoire absent ou invalide : " + champ);
        }

        private MessageInvalide invalide(String champ) {
            return new MessageInvalide(type + " : champ invalide : " + champ);
        }

        /** Valeur du champ, ou {@code null} s'il est absent ou JSON {@code null}. */
        private JsonNode valeur(String champ) {
            JsonNode v = noeud.get(champ);
            return v == null || v.isNull() ? null : v;
        }

        String texte(String champ) {
            JsonNode v = valeur(champ);
            if (v == null || !v.isTextual() || v.asText().isEmpty()) {
                throw absent(champ);
            }
            return v.asText();
        }

        String texteOuNull(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return null;
            }
            if (!v.isTextual()) {
                throw invalide(champ);
            }
            return v.asText();
        }

        int entier(String champ) {
            JsonNode v = valeur(champ);
            if (v == null || !v.isIntegralNumber() || !v.canConvertToInt()) {
                throw absent(champ);
            }
            return v.intValue();
        }

        long entierLong(String champ) {
            JsonNode v = valeur(champ);
            if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) {
                throw absent(champ);
            }
            return v.longValue();
        }

        Long entierLongOuNull(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return null;
            }
            if (!v.isIntegralNumber() || !v.canConvertToLong()) {
                throw invalide(champ);
            }
            return v.longValue();
        }

        boolean booleen(String champ) {
            JsonNode v = valeur(champ);
            if (v == null || !v.isBoolean()) {
                throw absent(champ);
            }
            return v.booleanValue();
        }

        Instant instantOuNull(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return null;
            }
            if (!v.isTextual()) {
                throw invalide(champ);
            }
            try {
                return Instant.parse(v.asText());
            } catch (DateTimeParseException e) {
                throw invalide(champ);
            }
        }

        Fini.Motif motifOuNull(String champ) {
            String t = texteOuNull(champ);
            if (t == null) {
                return null;
            }
            try {
                return Fini.Motif.valueOf(t);
            } catch (IllegalArgumentException e) {
                throw invalide(champ);
            }
        }

        List<String> listeTextes(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return List.of();
            }
            if (!v.isArray()) {
                throw invalide(champ);
            }
            List<String> liste = new ArrayList<>(v.size());
            for (JsonNode e : v) {
                if (!e.isTextual()) {
                    throw invalide(champ);
                }
                liste.add(e.asText());
            }
            return liste;
        }

        Map<String, String> tableTextes(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return Map.of();
            }
            if (!v.isObject()) {
                throw invalide(champ);
            }
            Map<String, String> table = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : v.properties()) {
                if (!e.getValue().isTextual()) {
                    throw invalide(champ);
                }
                table.put(e.getKey(), e.getValue().asText());
            }
            return table;
        }

        /** Résultats imbriqués du BONJOUR : des {@code FINI}, dont {@code "type"} peut être omis. */
        List<Fini> resultats(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return List.of();
            }
            if (!v.isArray()) {
                throw invalide(champ);
            }
            List<Fini> liste = new ArrayList<>(v.size());
            for (JsonNode e : v) {
                if (!e.isObject()) {
                    throw invalide(champ);
                }
                JsonNode t = e.get("type");
                if (t != null && !t.isNull() && !(t.isTextual() && "FINI".equals(t.asText()))) {
                    throw invalide(champ);
                }
                liste.add(decoderFini(new Champs("FINI", e)));
            }
            return liste;
        }
    }
}
