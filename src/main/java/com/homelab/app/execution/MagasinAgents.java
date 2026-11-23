package com.homelab.app.execution;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Part du magasin d'exécution propre aux runs {@code AGENT} (lot 13) : file de prêts par agent, remise atomique avec le
 * lancement, accusés, renvoi. Même objet que {@link MagasinExecutions} (un script touche le hash du run, la file de l'agent,
 * ses runs en cours et le flux d'événements). Les tables d'agents restent dans postgres ; seuls les runs vivent ici. Aucun
 * secret, variable de {@code LANCER} ni sortie brute n'est stocké.
 */
public interface MagasinAgents {

    /** Durée de vie de l'index {@code lancementId -> run} (contrat, pas un réglage : un FINI ou un ARRETER n'arrive pas plus tard). */
    long LANCEMENT_TTL_SECONDES = 7L * 24 * 3600;

    /** Run désigné par sa production et son identifiant. */
    record RunRef(long productionId, long runId) {
    }

    /** Lancement figé sur un run à sa remise ({@code recuLe} nul tant que l'agent n'a pas accusé). */
    record Lancement(String lancementId, long agentId, Instant remisLe, Instant recuLe) {
    }

    /** Remise demandée : le run reçoit ce {@code lancementId} s'il est encore prêt pour cet agent. */
    record Remise(long productionId, long runId, String lancementId) {
    }

    /**
     * WAITING -> PENDING d'un run {@code AGENT} prêt, mis dans la file de son agent au rang {@code score} (le plus petit sort
     * en premier). Pose l'instant de mise en file. Faux si le run n'est plus WAITING.
     */
    boolean preparerPourAgent(long productionId, long runId, long score, long agentId, Instant maintenant);

    /**
     * Runs prêts de l'agent, au plus {@code n}, dans l'ordre de remise. Les retries échus (file commune des runs AGENT) sont
     * d'abord ventilés vers la file de leur agent ; les entrées périmées (run plus PENDING, ou d'un autre agent) sont retirées.
     * Lecture : les runs restent dans la file jusqu'à leur remise.
     */
    List<RunRef> pretsPourAgent(long agentId, int n);

    /**
     * Remise atomique, dans l'ordre : pour chaque demande, CAS PENDING (prêt pour CET agent, sans retry en attente) -> RUNNING avec
     * {@code tentative + 1}, début, lancement figé, agent figé, {@code remisLe} = maintenant, {@code recuLe} effacé ; la production
     * passe RUNNING ; événement publié. S'arrête quand {@code runsMax} runs RUNNING sont atteints pour l'agent (le décompte est dans
     * le même script : jamais de dépassement, même concurrent). Le lot est ensuite acquitté (WAIT) ; non acquitté, tout le lot est
     * remis PENDING dans la file de l'agent et le résultat est VIDE : rien ne doit être envoyé.
     *
     * @return les runs effectivement remis (acquittés), dans l'ordre des demandes
     */
    List<RunRef> remettreAgentLot(long agentId, int runsMax, List<Remise> demandes, Instant maintenant);

    /** Runs RUNNING figés sur l'agent (les membres périmés de son ensemble sont retirés au passage). */
    int enCoursDeLAgent(long agentId);

    /** Taille de la file de l'agent (runs prêts non encore remis). */
    int enAttenteDeLAgent(long agentId);

    /** Lancement figé sur le run (conservé après sa fin, tant que le run existe) ; vide si jamais remis. */
    Optional<Lancement> lancement(long productionId, long runId);

    /** Run remis sous ce {@code lancementId} (même terminé, dans la limite de {@link #LANCEMENT_TTL_SECONDES}). */
    Optional<RunRef> runDuLancement(String lancementId);

    /** Runs RUNNING de l'agent remis avant {@code avant} et sans accusé : leur LANCER est à renvoyer. */
    List<RunRef> remisSansRecu(long agentId, Instant avant);

    /** Accusé RECU : posé une seule fois, si le run est RUNNING sous ce lancement et figé sur cet agent. */
    boolean marquerRecu(long agentId, String lancementId, Instant maintenant);

    /**
     * Réserve le renvoi : avance {@code remisLe} si le run est RUNNING sous ce lancement, sans accusé et remis avant {@code avant}.
     * Vrai pour un seul appelant par fenêtre.
     */
    boolean marquerRenvoi(String lancementId, Instant avant, Instant maintenant);

    /**
     * DEMARRE : début réel de la tentative et référence de sortie ({@code null} = inchangée), seulement si le run est RUNNING sous
     * ce lancement ; aucun statut touché.
     */
    boolean demarrageAgent(String lancementId, Instant debut, String sortie);
}
