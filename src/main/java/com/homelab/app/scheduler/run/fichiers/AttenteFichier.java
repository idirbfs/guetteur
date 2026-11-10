package com.homelab.app.scheduler.run.fichiers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Règle d'attente d'un fichier (job FILE_WATCH), en fonction pure : à chaque contrôle, l'observation courante et l'état
 * précédent (relu depuis {@code run.output_ref}) donnent la décision et le nouvel état. Rien n'est gardé en mémoire :
 * un redémarrage de l'ordonnanceur reprend l'attente là où elle en était.
 *
 * <ul>
 *   <li>{@link Mode#APPEARS} : conclu quand au moins un fichier correspond ET que l'ensemble des fichiers (noms et
 *       tailles) est inchangé depuis {@code stableSeconds} secondes (0 : dès la première observation) ;</li>
 *   <li>{@link Mode#DISAPPEARS} : conclu quand une observation réussie ne trouve aucun fichier ({@code stableSeconds}
 *       ne s'applique pas).</li>
 * </ul>
 */
public final class AttenteFichier {

    private static final String PREFIXE = "file-watch:";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AttenteFichier() {
    }

    public enum Mode { APPEARS, DISAPPEARS }

    public enum Issue { CONCLU, ATTENTE }

    /**
     * Ce qui est persisté entre deux contrôles : empreinte de l'ensemble de fichiers observé, date (epoch ms) de sa
     * première observation (empreinte nulle = rien d'observé) et message de la dernière erreur de contrôle
     * transitoire, déjà masqué (nul si le dernier contrôle a réussi).
     */
    public record Etat(String signature, long depuisMs, String erreur) {
        public static final Etat VIDE = new Etat(null, 0, null);

        public Etat(String signature, long depuisMs) {
            this(signature, depuisMs, null);
        }

        /** Même observation, avec l'erreur du dernier contrôle. */
        public Etat avecErreur(String message) {
            return new Etat(signature, depuisMs, message);
        }
    }

    /** Fichiers correspondants (nom -> taille) et leur empreinte, indépendante de l'ordre. */
    public record Observation(int nombre, String signature) {

        public static final Observation AUCUN = new Observation(0, "");

        public static Observation de(Map<String, Long> fichiers) {
            if (fichiers.isEmpty()) {
                return AUCUN;
            }
            StringBuilder s = new StringBuilder();
            new TreeMap<>(fichiers).forEach((nom, taille) -> s.append(nom).append('\t').append(taille).append('\n'));
            try {
                byte[] condense = MessageDigest.getInstance("SHA-256").digest(s.toString().getBytes(StandardCharsets.UTF_8));
                return new Observation(fichiers.size(), HexFormat.of().formatHex(condense, 0, 12));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        public boolean present() {
            return nombre > 0;
        }
    }

    public record Decision(Issue issue, Etat etat) {
    }

    public static Decision evaluer(Mode mode, long stableSeconds, Etat precedent, Observation observation,
                                   long maintenantMs) {
        if (mode == Mode.DISAPPEARS) {
            return new Decision(observation.present() ? Issue.ATTENTE : Issue.CONCLU, Etat.VIDE);
        }
        if (!observation.present()) {
            return new Decision(Issue.ATTENTE, Etat.VIDE);
        }
        if (stableSeconds <= 0) {
            return new Decision(Issue.CONCLU, new Etat(observation.signature(), maintenantMs));
        }
        if (observation.signature().equals(precedent.signature())) {
            boolean stable = maintenantMs - precedent.depuisMs() >= stableSeconds * 1000;
            return new Decision(stable ? Issue.CONCLU : Issue.ATTENTE,
                    new Etat(precedent.signature(), precedent.depuisMs()));
        }
        return new Decision(Issue.ATTENTE, new Etat(observation.signature(), maintenantMs));
    }

    /** Valeur de {@code run.output_ref} pour cet état ; {@code null} pour l'état vide (rien à conserver). */
    public static String ecrire(Etat etat) {
        if (Etat.VIDE.equals(etat)) {
            return null;
        }
        ObjectNode n = MAPPER.createObjectNode();
        n.put("sig", etat.signature());
        n.put("depuis", etat.depuisMs());
        if (etat.erreur() != null) {
            n.put("err", etat.erreur());
        }
        return PREFIXE + n;
    }

    /** Relit l'état ; toute valeur absente, étrangère ou corrompue donne {@link Etat#VIDE} (le chronomètre repart). */
    public static Etat lire(String outputRef) {
        if (outputRef == null || !outputRef.startsWith(PREFIXE)) {
            return Etat.VIDE;
        }
        try {
            JsonNode n = MAPPER.readTree(outputRef.substring(PREFIXE.length()));
            JsonNode sig = n.get("sig");
            JsonNode depuis = n.get("depuis");
            JsonNode err = n.get("err");
            if (sig == null || !(sig.isTextual() || sig.isNull()) || depuis == null || !depuis.isIntegralNumber()) {
                return Etat.VIDE;
            }
            return new Etat(sig.isNull() ? null : sig.asText(), depuis.asLong(),
                    err != null && err.isTextual() ? err.asText() : null);
        } catch (Exception e) {
            return Etat.VIDE;
        }
    }
}
