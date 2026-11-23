package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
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
    Set<String> CHAMPS_AUTORISES = Set.of("tentative", "debut", "fin", "instance", "code", "motif", "retardMs", "details");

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

    /** Inscrit (ou déplace) la production parmi les productions à évaluer, à évaluer à partir de {@code a} (reprise après une erreur). */
    void reinscrire(long productionId, Instant a);

    /** Runs de la file de prêts du type, dans l'ordre de sortie (lecture : tests et diagnostic). */
    List<Long> enFile(JobType type);

    /**
     * Retire de la file de prêts du type au plus {@code min(max, placesLibres)} runs (plus petit score d'abord), en sautant et
     * retirant les entrées périmées (run plus PENDING), et pose à chacun un jeton unique {@code <instance>:<nonce>} ; le statut
     * reste PENDING. Pour {@code K8S_JOB}, {@code limiteGlobale} > 0 borne les runs en cours (compteur global, incrémenté par run
     * pris) ; 0 = aucune borne. Atomique : jamais le même run pour deux appelants.
     */
    default List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance) {
        return prendre(type, max, placesLibres, limiteGlobale, instance, Instant.now());
    }

    /**
     * Comme {@link #prendre(JobType, int, int, int, String)}, en inscrivant chaque prise à l'instant {@code maintenant} : une
     * prise qui n'aboutit pas à un démarrage est reprise par {@link #reprendrePrisesPerimees}.
     */
    List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance, Instant maintenant);

    /**
     * Remet dans leur file de prêts (à leur rang d'origine) les runs {@code PENDING} qui portent encore un jeton de prise posé
     * il y a au moins {@code delaiMs} (réplique morte entre la prise et le démarrage, lancement abandonné). Le jeton est retiré :
     * l'ancien porteur ne peut plus démarrer le run. Compteur K8S rendu. Au plus {@code n} prises examinées.
     */
    int reprendrePrisesPerimees(Instant maintenant, long delaiMs, int n);

    /**
     * Clôture : la production passe à {@code cible} ({@code DONE_OK} ou {@code DONE_KO}), est retirée des actives, des actives de
     * sa chaîne et des productions à évaluer, et ajoutée au flux d'archivage. Refusée (faux) si un run est encore
     * {@code WAITING}, {@code PENDING}, {@code RUNNING} ou {@code HELD} au moment du script, ou si la production est déjà close.
     */
    boolean cloturer(long productionId, ProductionStatus cible, Instant maintenant);

    /** Marque la production en erreur (job ERREUR_APPLICATION) ; le premier message est conservé. Faux si déjà marquée ou inconnue. */
    boolean marquerEnErreur(long productionId, String message);

    boolean enErreur(long productionId);

    Optional<String> messageErreur(long productionId);

    /** Productions clôturées à archiver, dans l'ordre du flux (lecture : tests et archiveur). */
    List<Long> aArchiver();

    /**
     * PENDING -> RUNNING d'un run pris (le jeton doit être celui de la prise) : tentative + 1, début = {@code maintenant},
     * instance déduite du jeton, jeton consommé, retard = maintenant - mise en file (écrit dans le magasin seulement). Le
     * démarrage doit ensuite être acquitté (WAIT) ; sinon le run est remis en file et rien ne doit être lancé.
     */
    default ResultatDemarrage demarrer(long productionId, long runId, String jeton, Instant maintenant) {
        return demarrerLot(List.of(new Prise(productionId, runId, jeton)), maintenant).get(0);
    }

    /**
     * Démarre un lot de runs pris ({@link #demarrer} pour chacun) et fait acquitter le lot en UNE attente de réplication :
     * si elle échoue, tous les runs démarrés par ce lot sont remis en file ({@code NON_ACQUITTE}) et rien ne doit être lancé.
     * Un résultat par prise, dans l'ordre. Une prise {@code PERDU} (jeton ou statut différent) n'entre pas dans l'attente.
     */
    List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant);

    /**
     * RUNNING -> PENDING d'un run de cette instance (tentative - 1, début et instance effacés), remis dans sa file à son
     * rang d'origine, compteur K8S rendu. Faux si le run n'est plus RUNNING ou est à une autre instance.
     */
    boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant);

    /** Compteur global des runs K8S_JOB pris ou en cours (lecture). */
    int k8sEnCours();

    /**
     * Fin d'un run : CAS {@code RUNNING} (et, si {@code tentative} est non nul, sur CETTE tentative) vers {@code DONE_OK} ou
     * {@code DONE_KO}, avec la fin, le code et les détails (déjà masqués, bornés à {@link EtatRun#DETAILS_MAX}). Rend la place
     * K8S, retire la correspondance run -> production et la prise, réinscrit la production à évaluer (ses successeurs en
     * dépendent) et publie l'événement. {@code PERDUE} si le run n'est plus {@code RUNNING} sur cette tentative (fin rejouée,
     * tentative périmée, arrêt opérateur) : rien n'est alors modifié.
     */
    ResultatTransition terminer(long productionId, long runId, Integer tentative, RunStatus cible, Integer code, String details,
                                Instant maintenant);

    /**
     * Échec suivi d'un nouvel essai : CAS {@code RUNNING} sur cette tentative vers {@code PENDING} avec {@code prochainEssai} et
     * une échéance {@code retry:<production>:<run>} ; la tentative est conservée (le démarrage suivant l'incrémente). Le run
     * n'est PAS mis en file : {@link #relancerRetries} le fait à l'échéance. Mêmes effets de bord que {@link #terminer}, sans
     * réinscrire la production.
     */
    ResultatTransition planifierRetry(long productionId, long runId, int tentative, Integer code, String details,
                                      Instant maintenant, Instant prochainEssai);

    /**
     * Remet dans leur file de prêts (à leur rang d'origine) les runs dont l'échéance de retry est atteinte, au plus {@code n}.
     * Chaque échéance est retirée avant d'être traitée : une seule réplique la prend. Renvoie le nombre de runs remis.
     */
    int relancerRetries(Instant maintenant, int n);

    /** Production d'un run {@code RUNNING} (la correspondance n'existe que pendant l'exécution) ; vide sinon. */
    OptionalLong productionDuRun(long runId);

    /**
     * Enregistre la référence de sortie (ex. Job K8S créé ; jamais un contenu) d'un run encore {@code RUNNING}, sans changer son
     * statut. Faux si le run n'est plus {@code RUNNING}.
     */
    boolean referencerSiRunning(long productionId, long runId, String sortie);

    /** Lit les événements publiés après l'identifiant donné ("0" = depuis le début), au plus n. */
    List<Evenement> evenements(String apres, int n);

    // ---- Actions opérateur (lot 12) ----

    /**
     * Action d'opérateur sur un run, atomique. Le run sort du circuit d'exécution s'il n'y reste pas (file de prêts, prise, échéance
     * de retry, correspondance run -> production, place K8S) ; les runs remis en jeu réinscrivent la production à évaluer.
     * {@code cible} ne sert qu'à {@link ActionRun#DEFINIR}. {@code trace} (jamais de secret) est ajoutée aux détails, bornée à
     * {@link EtatRun#DETAILS_MAX} (fin conservée) ; pour {@code DEFINIR} elle est placée en tête.
     */
    ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace, Instant maintenant);

    /**
     * Action d'opérateur sur une production, atomique. {@code nouveauxRuns} (runs {@code WAITING} des étapes ajoutées à la chaîne
     * depuis la création) et {@code versionChaine} (> 0) ne servent qu'à {@link ActionProduction#RELANCER}.
     */
    ResultatAction agirSurProduction(long productionId, ActionProduction action, String trace, Instant maintenant,
                                     int versionChaine, List<EtatRun> nouveauxRuns);

    /** Production d'un run quel que soit son statut : runs en cours, productions actives, puis productions closes à archiver. */
    OptionalLong localiserRun(long runId);

    /**
     * Recharge dans le magasin une production archivée (action d'un opérateur) : production, runs, mise en erreur, runs forcés,
     * clé d'unicité reposée, {@code epoch} incrémenté. Idempotent : faux si la production existe déjà (rien n'est écrit).
     */
    boolean recharger(ProductionArchivee archivee);

    /**
     * Retire du magasin une production rechargée dont l'action a été refusée : seulement si elle est close et rechargée sans
     * avoir été rouverte depuis ({@code epoch} = 1). Faux sinon, rien n'est supprimé.
     */
    boolean retirerRechargee(long productionId);

    /** Vrai si le run a été « forcé OK » par un opérateur (historique, conservé par la reprise). */
    boolean estForce(long productionId, long runId);

    /**
     * Génération de la production : 0 à la création, +1 à chaque rechargement depuis l'archive et à chaque réouverture d'une
     * production close. L'archiveur ne doit purger une production close que si l'{@code epoch} n'a pas changé depuis sa lecture.
     */
    int epoch(long productionId);

    /** Longueur maximale du message d'erreur d'application. */
    int MESSAGE_ERREUR_MAX = 500;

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
        for (Map.Entry<String, String> champ : champs.entrySet()) {
            if (!CHAMPS_AUTORISES.contains(champ.getKey())) {
                throw new IllegalArgumentException("Champ refusé dans le magasin d'exécution : " + champ.getKey());
            }
            if ("details".equals(champ.getKey()) && champ.getValue() != null && champ.getValue().length() > EtatRun.DETAILS_MAX) {
                throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
            }
        }
    }
}
