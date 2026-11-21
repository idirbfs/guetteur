package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.web.RequeteInvalide;

import java.util.SplittableRandom;

/**
 * Job de type SIMULE (tests de charge, #127) : le run n'exécute rien, il dure un temps tiré au sort puis réussit ou
 * échoue selon un taux. Payload {@code {"dureeMs":30000,"jitterMs":10000,"tauxEchec":0.05,"mode":"poll|thread"}} (tous les
 * champs facultatifs, champs inconnus refusés). Pur : ni base ni horloge.
 *
 * <p>Le tirage est <b>déterministe</b> : la graine est faite de l'id du run et du numéro de tentative. Rejouer la même
 * campagne donne les mêmes durées et les mêmes échecs, et le résultat ne dépend d'aucun état en mémoire (il survit au
 * redémarrage et au changement de réplique). Une nouvelle tentative (retry) fait un nouveau tirage.
 */
public final class Simulation {

    /** Durée maximale d'un run simulé (24 h), jitter compris. */
    public static final long DUREE_MAX_MS = 24L * 3600 * 1000;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Mode d'attente : {@code POLL} (défaut) ne tient aucun thread, la fin est constatée par le poll du moteur ;
     * {@code THREAD} occupe un thread du pool pendant toute la durée, comme SHELL (places d'exécution, lancement par lot).
     */
    public enum Mode { POLL, THREAD }

    /** Paramètres lus du payload. */
    public record Parametres(long dureeMs, long jitterMs, double tauxEchec, Mode mode) {
    }

    /** Résultat du tirage d'une tentative. */
    public record Tirage(long dureeMs, boolean echec) {
    }

    private Simulation() {
    }

    /** {@link RequeteInvalide} si les jobs simulés sont désactivés ({@code scheduler.simulation.enabled=false}). */
    public static void verifierActive(boolean active) {
        if (!active) {
            throw new RequeteInvalide("Jobs simulés désactivés (scheduler.simulation.enabled=false) : réservés aux tests de charge");
        }
    }

    /** Payload vide ou nul : paramètres par défaut (durée nulle, aucun échec). {@link RequeteInvalide} si invalide. */
    public static Parametres lire(String payload) {
        if (payload == null || payload.isBlank()) {
            return new Parametres(0, 0, 0, Mode.POLL);
        }
        JsonNode racine;
        try {
            racine = JSON.readTree(payload);
        } catch (Exception e) {
            throw new RequeteInvalide("Payload de job simulé invalide (JSON attendu)");
        }
        if (racine == null || !racine.isObject()) {
            throw new RequeteInvalide("Payload de job simulé invalide : un objet JSON est attendu");
        }
        racine.fieldNames().forEachRemaining(nom -> {
            if (!java.util.Set.of("dureeMs", "jitterMs", "tauxEchec", "mode").contains(nom)) {
                throw new RequeteInvalide("Payload de job simulé : champ inconnu « " + nom + " »");
            }
        });
        long duree = entier(racine, "dureeMs");
        long jitter = entier(racine, "jitterMs");
        if (duree + jitter > DUREE_MAX_MS) {
            throw new RequeteInvalide("Payload de job simulé : dureeMs + jitterMs limités à " + DUREE_MAX_MS + " ms (24 h)");
        }
        double taux = 0;
        JsonNode t = racine.get("tauxEchec");
        if (t != null && !t.isNull()) {
            if (!t.isNumber() || t.asDouble() < 0 || t.asDouble() > 1) {
                throw new RequeteInvalide("Payload de job simulé : tauxEchec doit être un nombre entre 0 et 1");
            }
            taux = t.asDouble();
        }
        Mode mode = Mode.POLL;
        JsonNode m = racine.get("mode");
        if (m != null && !m.isNull()) {
            if (m.isTextual() && "poll".equalsIgnoreCase(m.asText())) {
                mode = Mode.POLL;
            } else if (m.isTextual() && "thread".equalsIgnoreCase(m.asText())) {
                mode = Mode.THREAD;
            } else {
                throw new RequeteInvalide("Payload de job simulé : mode inconnu (valeurs admises : « poll », « thread »)");
            }
        }
        return new Parametres(duree, jitter, taux, mode);
    }

    private static long entier(JsonNode racine, String champ) {
        JsonNode v = racine.get(champ);
        if (v == null || v.isNull()) {
            return 0;
        }
        if (!v.canConvertToLong() || !v.isIntegralNumber() || v.asLong() < 0) {
            throw new RequeteInvalide("Payload de job simulé : " + champ + " doit être un entier positif ou nul (ms)");
        }
        return v.asLong();
    }

    /** Tirage reproductible de la tentative {@code tentative} du run {@code runId}. */
    public static Tirage tirer(Parametres p, long runId, int tentative) {
        SplittableRandom aleatoire = new SplittableRandom(runId * 0x9E3779B97F4A7C15L + tentative);
        long ecart = p.jitterMs() > 0 ? aleatoire.nextLong(-p.jitterMs(), p.jitterMs() + 1) : 0;
        long duree = Math.max(0, p.dureeMs() + ecart);
        boolean echec = p.tauxEchec() > 0 && aleatoire.nextDouble() < p.tauxEchec();
        return new Tirage(duree, echec);
    }
}
