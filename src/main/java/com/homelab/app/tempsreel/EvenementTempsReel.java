package com.homelab.app.tempsreel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Indice d'état poussé aux clients : jamais de donnée métier, seulement ce qui a changé (le client relit en REST).
 *
 * <p>{@code chainId}, {@code productionId} ou {@code codeApplication} peuvent être {@code null} à l'émission : le
 * publicateur complète alors l'événement par lecture SQL, hors du chemin de l'appelant. {@code codeApplication}
 * sert au filtre ACL et n'apparaît jamais dans la trame.
 *
 * @param type            RUN_UPDATED, PRODUCTION_UPDATED, CHAIN_UPDATED ou AGENT_UPDATED
 * @param chainId         chaîne concernée (obligatoire une fois l'événement complété)
 * @param productionId    production concernée, ou {@code null} (CHAIN_UPDATED)
 * @param runId           run concerné, ou {@code null}
 * @param statut          statut du run ou de la production, {@code null} pour CHAIN_UPDATED
 * @param ts              instant d'émission
 * @param codeApplication code de l'application de la chaîne (filtre ACL), interne
 * @param agentId         agent concerné (AGENT_UPDATED uniquement), sinon {@code null}
 * @param codeEnvironnement code de l'environnement de la chaîne (filtre ACL des droits d'environnement), interne,
 *                        jamais dans la trame ; {@code null} = pas encore résolu (ou ancienne réplique)
 */
public record EvenementTempsReel(Type type, Long chainId, Long productionId, Long runId, String statut, Instant ts,
                                 String codeApplication, Long agentId, String codeEnvironnement) {

    public enum Type {
        RUN_UPDATED, PRODUCTION_UPDATED, CHAIN_UPDATED,
        /** État d'un agent d'exécution modifié (connexion, suspension, version…) ; sans chaîne ni application. */
        AGENT_UPDATED,
        /**
         * Instances du serveur modifiées (runs locaux en cours, état de vidange, leader…) : indice sans donnée, l'écran
         * relit {@code /instances}. Diffusé localement par chaque réplique ({@link AnnonceInstances}), jamais par l'outbox.
         */
        INSTANCE_UPDATED,
        /**
         * Runs modifiés (cumuls avancés ou nombre de runs en cours changé) : indice sans donnée, la page Runs relit
         * {@code /runs/statistiques}. Diffusé localement par chaque réplique ({@link AnnonceRuns}), jamais par l'outbox.
         */
        RUNS_UPDATED
    }

    /** Sans code d'environnement (complété par le publicateur). */
    public EvenementTempsReel(Type type, Long chainId, Long productionId, Long runId, String statut, Instant ts,
                              String codeApplication, Long agentId) {
        this(type, chainId, productionId, runId, statut, ts, codeApplication, agentId, null);
    }

    /** Événement d'une chaîne, d'une production ou d'un run : sans agent. */
    public EvenementTempsReel(Type type, Long chainId, Long productionId, Long runId, String statut, Instant ts,
                              String codeApplication) {
        this(type, chainId, productionId, runId, statut, ts, codeApplication, null);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Run dont le statut vient de changer ; chaîne et production sont complétées par le publicateur. */
    public static EvenementTempsReel run(Long runId, String statut) {
        return new EvenementTempsReel(Type.RUN_UPDATED, null, null, runId, statut, null, null);
    }

    /** Run dont on connaît déjà le contexte (aucune lecture à faire). */
    public static EvenementTempsReel run(Long chainId, Long productionId, Long runId, String statut,
                                         String codeApplication) {
        return new EvenementTempsReel(Type.RUN_UPDATED, chainId, productionId, runId, statut, null, codeApplication);
    }

    /** Production dont le statut vient de changer ; la chaîne est complétée par le publicateur. */
    public static EvenementTempsReel production(Long productionId, String statut) {
        return new EvenementTempsReel(Type.PRODUCTION_UPDATED, null, productionId, null, statut, null, null);
    }

    public static EvenementTempsReel production(Long chainId, Long productionId, String statut,
                                                String codeApplication) {
        return new EvenementTempsReel(Type.PRODUCTION_UPDATED, chainId, productionId, null, statut, null,
                codeApplication);
    }

    /** Conception d'une chaîne modifiée ; le code d'application est complété par le publicateur. */
    public static EvenementTempsReel chaine(Long chainId) {
        return new EvenementTempsReel(Type.CHAIN_UPDATED, chainId, null, null, null, null, null);
    }

    public static EvenementTempsReel chaine(Long chainId, String codeApplication) {
        return new EvenementTempsReel(Type.CHAIN_UPDATED, chainId, null, null, null, null, codeApplication);
    }

    /** Chaîne dont on connaît déjà les deux codes (suppression : la chaîne n'existera plus à la diffusion). */
    public static EvenementTempsReel chaine(Long chainId, String codeApplication, String codeEnvironnement) {
        return new EvenementTempsReel(Type.CHAIN_UPDATED, chainId, null, null, null, null, codeApplication, null,
                codeEnvironnement);
    }

    /**
     * État d'un agent modifié. Aucune chaîne ni application : l'événement n'est visible que des sessions sans
     * restriction d'application (administrateurs, opérateurs, ou sécurité désactivée).
     */
    public static EvenementTempsReel agent(Long agentId) {
        return new EvenementTempsReel(Type.AGENT_UPDATED, null, null, null, null, null, null, agentId);
    }

    /** Instances du serveur modifiées : ni chaîne, ni application, ni agent. */
    public static EvenementTempsReel instances() {
        return new EvenementTempsReel(Type.INSTANCE_UPDATED, null, null, null, null, null, null, null);
    }

    /** Runs modifiés : ni chaîne, ni application, ni agent. */
    public static EvenementTempsReel runs() {
        return new EvenementTempsReel(Type.RUNS_UPDATED, null, null, null, null, null, null, null);
    }

    public EvenementTempsReel avecTs(Instant instant) {
        return new EvenementTempsReel(type, chainId, productionId, runId, statut, instant, codeApplication, agentId, codeEnvironnement);
    }

    public EvenementTempsReel avecContexte(Long chaine, Long production, String code, String environnement) {
        return new EvenementTempsReel(type, chaine, production, runId, statut, ts, code, agentId, environnement);
    }

    /** Trame JSON du contrat : {@code {"type","chainId","productionId","runId","status","ts"}}, champs nuls inclus. */
    public String versJson() {
        Map<String, Object> trame = new LinkedHashMap<>();
        trame.put("type", type.name());
        if (type == Type.INSTANCE_UPDATED || type == Type.RUNS_UPDATED) {
            trame.put("ts", ts == null ? null : ts.toString()); // {"type","ts"} : le client relit en REST
            return ecrire(trame);
        }
        if (type == Type.AGENT_UPDATED) {
            // trame propre aux agents : {"type","agentId","ts"}, rien d'autre
            trame.put("agentId", agentId);
            trame.put("ts", ts == null ? null : ts.toString());
            return ecrire(trame);
        }
        trame.put("chainId", chainId);
        trame.put("productionId", productionId);
        trame.put("runId", runId);
        trame.put("status", statut);
        trame.put("ts", ts == null ? null : ts.toString());
        return ecrire(trame);
    }

    private static String ecrire(Map<String, Object> trame) {
        try {
            return JSON.writeValueAsString(trame);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Trame temps réel impossible à sérialiser", e);
        }
    }
}
