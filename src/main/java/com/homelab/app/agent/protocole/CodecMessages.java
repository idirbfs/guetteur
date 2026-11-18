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
import com.homelab.app.agent.protocole.MessageAgent.EtapeMaj;
import com.homelab.app.agent.protocole.MessageAgent.Lancer;
import com.homelab.app.agent.protocole.MessageAgent.MajSuperviseur;
import com.homelab.app.agent.protocole.MessageAgent.RapportMajSuperviseur;
import com.homelab.app.agent.protocole.MessageAgent.Recu;
import com.homelab.app.agent.protocole.MessageAgent.Refus;
import com.homelab.app.agent.protocole.MessageAgent.Suspension;
import com.homelab.app.agent.protocole.MessageAgent.Vidange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 *       Aucune coercition sur les champs obligatoires (« 0 » n'est pas un entier).</li>
 *   <li>Obligatoires : ce sans quoi le serveur ne peut pas agir — les identifiants ({@code lancementId}, {@code runId}),
 *       et par type : BONJOUR {@code nom, version, protocole} ; BIENVENUE {@code runsMax, suspendu, battementSecondes} ;
 *       REFUS {@code raison} ; BATTEMENT {@code runsEnCours} ; LANCER {@code script, timeoutSeconds} ; FINI {@code code} ;
 *       SUSPENSION {@code suspendu}.</li>
 *   <li>Facultatifs : tous les {@code ts}, BONJOUR {@code java, os, hote, capacites, instance}, DEMARRE {@code pid}, FINI {@code finSortie,
 *       motif}. Absents ou nuls : acceptés. {@code BONJOUR.instance} invalide (non texte, vide, hors {@code [A-Za-z0-9-]{1,36}}) = absente. <b>Tolérants</b> : un {@code ts} illisible, un {@code motif} inconnu (ou non
 *       texte) et une {@code finSortie} non texte deviennent {@code null} au lieu de faire refuser le message. Raison :
 *       un message refusé n'est jamais acquitté, l'agent garde le résultat et le renvoie à chaque connexion ; ces
 *       champs ne doivent donc pas pouvoir bloquer un résultat (ni, via {@code BONJOUR.resultats}, l'enregistrement de
 *       l'agent). Seuls {@code lancementId} et {@code code} rendent un {@code FINI} irrécupérable.</li>
 *   <li>Collections ({@code enCours, resultats, args, variables}) : absentes ou nulles = vides.</li>
 *   <li>{@code BONJOUR.resultats} : lecture <b>par entrée</b>. Une entrée irrécupérable (pas un objet, {@code type}
 *       différent de {@code FINI}, {@code lancementId} ou {@code code} absent ou invalide) est écartée et signalée par
 *       un avertissement sans valeur ; les autres sont conservées et le {@code BONJOUR} reste valide. Les {@code FINI}
 *       imbriqués peuvent omettre {@code "type"}.</li>
 * </ul>
 *
 * <p>Les messages d'erreur ne contiennent jamais la valeur d'un champ reçu (un {@code LANCER} porte des secrets) :
 * seuls le type du message et le nom du champ sont cités, plus un {@code type} inconnu (tronqué à 40 caractères).
 * La cause Jackson n'est pas conservée et son texte non plus : il recopie un extrait du message reçu. Sans état,
 * thread-safe.
 */
public final class CodecMessages {

    /** Message reçu illisible, de type inconnu ou dont un champ obligatoire manque ou est mal typé. */
    public static final class MessageInvalide extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public MessageInvalide(String message) {
            super(message);
        }
    }

    private static final Logger JOURNAL = LoggerFactory.getLogger(CodecMessages.class);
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
                if (!b.capacites().isEmpty()) { // facultatif : omis s'il est vide (format historique inchangé)
                    ArrayNode capacites = n.putArray("capacites");
                    b.capacites().forEach(capacites::add);
                }
                if (b.instance() != null) { // facultatif : omis s'il est absent (format historique inchangé)
                    n.put("instance", b.instance());
                }
                if (b.vidange()) { // facultatif : écrit seulement pendant l'arrêt de l'agent
                    n.put("vidange", true);
                }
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
            case Vidange v -> entete("VIDANGE");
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
            case MajSuperviseur ms -> {
                ObjectNode n = entete("MAJ_SUPERVISEUR");
                n.put("ordreId", ms.ordreId());
                n.put("version", ms.version());
                n.put("sha256", ms.sha256());
                n.put("taille", ms.taille());
                n.put("javaMinimum", ms.javaMinimum());
                yield n;
            }
            case RapportMajSuperviseur r -> {
                ObjectNode n = entete("RAPPORT_MAJ_SUPERVISEUR");
                n.put("ordreId", r.ordreId());
                n.put("etape", r.etape().name());
                n.put("message", r.message());
                n.put("versionInstallee", r.versionInstallee());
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
            // Ni cause ni texte de Jackson : il recopie un extrait du message reçu (jeton non reconnu, etc.), qui
            // peut porter des secrets. Texte fixe.
            throw new MessageInvalide("JSON illisible");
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
                    c.listeTextes("enCours"), c.resultats("resultats"), c.listeTextes("capacites"),
                    c.texteTolerantOuNull("instance"),
                    n.path("vidange").isBoolean() && n.get("vidange").asBoolean());
            case "VIDANGE" -> new Vidange();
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
            case "MAJ_SUPERVISEUR" -> new MajSuperviseur(c.entierLong("ordreId"), c.texte("version"),
                    c.texte("sha256"), c.entierLong("taille"), c.entier("javaMinimum"));
            case "RAPPORT_MAJ_SUPERVISEUR" -> new RapportMajSuperviseur(c.entierLong("ordreId"), c.etapeMaj("etape"),
                    c.texteTolerantOuNull("message"), c.texteTolerantOuNull("versionInstallee"));
            default -> throw new MessageInvalide("Type de message inconnu : " + afficher(type));
        };
    }

    private static Fini decoderFini(Champs c) {
        return new Fini(c.texte("lancementId"), c.entier("code"), c.instantOuNull("ts"),
                c.texteTolerantOuNull("finSortie"), c.motifOuNull("motif"));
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

        /** Horodatage facultatif et indicatif : absent, nul ou illisible (non texte, ISO-8601 UTC invalide) => null. */
        Instant instantOuNull(String champ) {
            JsonNode v = valeur(champ);
            if (v == null || !v.isTextual()) {
                return null;
            }
            try {
                return Instant.parse(v.asText());
            } catch (DateTimeParseException e) {
                return null;
            }
        }

        /** Texte facultatif tolérant : absent, nul ou non texte => null (ne doit pas bloquer un résultat). */
        String texteTolerantOuNull(String champ) {
            JsonNode v = valeur(champ);
            return v == null || !v.isTextual() ? null : v.asText();
        }

        /** Motif facultatif tolérant : absent, nul, non texte ou inconnu (agent plus récent) => null. */
        Fini.Motif motifOuNull(String champ) {
            String t = texteTolerantOuNull(champ);
            if (t == null) {
                return null;
            }
            try {
                return Fini.Motif.valueOf(t);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        /** Étape obligatoire : absente, non texte ou inconnue => message invalide. */
        EtapeMaj etapeMaj(String champ) {
            String t = texte(champ);
            try {
                return EtapeMaj.valueOf(t);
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

        /**
         * Résultats imbriqués du BONJOUR : des {@code FINI}, dont {@code "type"} peut être omis. Lecture par entrée :
         * une entrée irrécupérable est écartée (comptée, signalée sans valeur) et ne rend pas le BONJOUR invalide, sinon
         * un seul résultat mal formé empêcherait l'agent de s'enregistrer et bloquerait tous ses autres résultats.
         */
        List<Fini> resultats(String champ) {
            JsonNode v = valeur(champ);
            if (v == null) {
                return List.of();
            }
            if (!v.isArray()) {
                throw invalide(champ);
            }
            List<Fini> liste = new ArrayList<>(v.size());
            int ecartes = 0;
            for (JsonNode e : v) {
                Fini f = finiImbriqueOuNull(e);
                if (f == null) {
                    ecartes++;
                } else {
                    liste.add(f);
                }
            }
            if (ecartes > 0) {
                JOURNAL.warn("{} : {} résultat(s) irrécupérable(s) écarté(s) sur {} (lancementId ou code absent ou invalide)",
                        type, ecartes, v.size());
            }
            return liste;
        }

        private static Fini finiImbriqueOuNull(JsonNode e) {
            if (!e.isObject()) {
                return null;
            }
            JsonNode t = e.get("type");
            if (t != null && !t.isNull() && !(t.isTextual() && "FINI".equals(t.asText()))) {
                return null;
            }
            try {
                return decoderFini(new Champs("FINI", e));
            } catch (MessageInvalide ignore) {
                return null;
            }
        }
    }
}
