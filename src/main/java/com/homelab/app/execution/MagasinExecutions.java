package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/** Port du stockage de l'état d'exécution (productions et runs actifs) : implémentations Redis et mémoire. */
public interface MagasinExecutions {

    /** Champs que {@link #transition} accepte ; tout autre (secret, payload…) est refusé. */
    Set<String> CHAMPS_AUTORISES = Set.of("tentative", "debut", "fin", "instance", "code", "motif", "retardMs");

    /**
     * Crée la production et ses runs, de façon idempotente. Renvoie {@code production.id()} si elle est créée, sinon l'id
     * de la production déjà existante pour (chaîne, date, occurrence) : un rejeu après un délai dépassé est sans ambiguïté.
     * Met aussi à jour la dernière occurrence de (chaîne, date) et l'ensemble des productions actives de la chaîne.
     */
    long creerProduction(EtatProduction production, List<EtatRun> runs);

    /** Plus grande occurrence créée pour (chaîne, date) ; vide si aucune. */
    OptionalInt derniereOccurrence(long chaineId, LocalDate date);

    /** Id de la production créée pour (chaîne, date, occurrence) ; vide si aucune. */
    OptionalLong idProduction(long chaineId, LocalDate date, int occurrence);

    /** Vrai si la chaîne a au moins une production active (ajoutée à la création, retirée à la clôture). */
    boolean chaineActive(long chaineId);

    Optional<EtatProduction> production(long productionId);

    Optional<EtatRun> run(long productionId, long runId);

    List<EtatRun> runs(long productionId);

    /** CAS atomique : statut attendu -> cible + champs ; publie un événement si FAITE. */
    ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible, Map<String, String> champs);

    /**
     * WAITING -> PENDING d'un run prêt et mise dans la file de prêts de son type, au rang {@code score} (le plus petit sort
     * en premier). Pose l'instant de mise en file (début de l'attente du démarrage). Faux si le run n'est plus WAITING.
     */
    boolean preparer(long productionId, long runId, long score, Instant maintenant);

    /** Productions à évaluer dont la date prévue est atteinte (score <= maintenant), au plus n ; inscrites à la création. */
    List<Long> aEvaluer(Instant maintenant, int n);

    /** Retire la production des productions à évaluer. */
    void evaluee(long productionId);

    /** Runs de la file de prêts du type, dans l'ordre de sortie (lecture : tests et diagnostic). */
    List<Long> enFile(JobType type);

    /**
     * Retire de la file de prêts du type au plus {@code min(max, placesLibres)} runs (plus petit score d'abord), en sautant et
     * retirant les entrées périmées (run plus PENDING), et pose à chacun un jeton unique {@code <instance>:<nonce>} ; le statut
     * reste PENDING. Pour {@code K8S_JOB}, {@code limiteGlobale} > 0 borne les runs en cours (compteur global, incrémenté par run
     * pris) ; 0 = aucune borne. Atomique : jamais le même run pour deux appelants.
     */
    List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance);

    /**
     * PENDING -> RUNNING d'un run pris (le jeton doit être celui de la prise) : tentative + 1, début = {@code maintenant},
     * instance déduite du jeton, jeton consommé, retard = maintenant - mise en file (écrit dans le magasin seulement). Le
     * démarrage doit ensuite être acquitté (WAIT) ; sinon le run est remis en file et rien ne doit être lancé.
     */
    ResultatDemarrage demarrer(long productionId, long runId, String jeton, Instant maintenant);

    /**
     * RUNNING -> PENDING d'un run de cette instance (tentative - 1, début et instance effacés), remis dans sa file à son
     * rang d'origine, compteur K8S rendu. Faux si le run n'est plus RUNNING ou est à une autre instance.
     */
    boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant);

    /** Compteur global des runs K8S_JOB pris ou en cours (lecture). */
    int k8sEnCours();

    /** Lit les événements publiés après l'identifiant donné ("0" = depuis le début), au plus n. */
    List<Evenement> evenements(String apres, int n);

    // ---- archive (lot 9) -----------------------------------------------------------------------------------------

    /**
     * Demande l'archivage d'une production terminée : ajoute {@code production=<id>} au flux {@code app0000:archive}. Le script
     * de clôture (lot 5) fait de même ; cette méthode sert aux tests et aux reprises.
     */
    void demanderArchivage(long productionId);

    /**
     * Lit au plus {@code n} demandes pour ce consommateur du groupe {@code archiveur} : les nouvelles, puis celles livrées à un
     * consommateur (même ce consommateur) et restées sans accusé depuis plus de {@code reclamerApresMs} (crash, échec).
     */
    List<DemandeArchivage> aArchiver(String consommateur, int n, long reclamerApresMs);

    /** Production et runs avec leurs champs supplémentaires ; vide si la production n'existe plus. */
    Optional<ProductionArchivable> lireArchivable(long productionId);

    /**
     * Supprime les clés d'une production TERMINALE (hash, runs, attente, index des actives et de la chaîne) et fait expirer
     * dans {@code gardeUniciteS} secondes sa clé d'unicité et, si elle vaut cette occurrence, la dernière occurrence de
     * (chaîne, date) ; 0 = suppression immédiate. Faux (rien supprimé) si la production n'est pas terminale ou n'existe plus.
     */
    boolean purger(long productionId, long gardeUniciteS);

    /** Accuse réception de la demande (retrait du flux). */
    void acquitterArchivage(String entreeId);

    /** Demandes encore dans le flux (en attente ou livrées sans accusé). */
    long archivesEnAttente();

    /** Productions encore dans le magasin pour cette chaîne : actives, ou terminées et non encore archivées. */
    List<EtatProduction> productionsDeLaChaine(long chaineId);

    /**
     * Suppression d'une application : supprime sans archiver, y compris les clés d'unicité, toutes les productions de la chaîne.
     * Renvoie le nombre de runs supprimés.
     */
    int supprimerProductionsDeLaChaine(long chaineId);

    /** Refuse un {@code details} trop long (écrit seulement à la création). */
    static void verifierDetails(List<EtatRun> runs) {
        for (EtatRun r : runs) {
            if (r.details() != null && r.details().length() > EtatRun.DETAILS_MAX) {
                throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
            }
        }
    }

    /** Refuse tout champ hors liste blanche : aucun secret ni payload ne doit atteindre le magasin. */
    static void verifierChamps(Map<String, String> champs) {
        for (String nom : champs.keySet()) {
            if (!CHAMPS_AUTORISES.contains(nom)) {
                throw new IllegalArgumentException("Champ refusé dans le magasin d'exécution : " + nom);
            }
        }
    }
}
