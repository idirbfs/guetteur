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

    /** Nombre de shards (instances Redis) derrière ce magasin ; 1 pour un magasin unique. */
    default int nombreDeShards() {
        return 1;
    }

    /** Magasin du shard {@code shard} (boucles par shard) ; un magasin unique se renvoie lui-même. */
    default MagasinExecutions pourShard(int shard) {
        return this;
    }

    /** Champs que {@link #transition} accepte ; tout autre (secret, payload…) est refusé. */
    Set<String> CHAMPS_AUTORISES = Set.of("tentative", "debut", "fin", "instance", "code", "motif", "retardMs", "details");

    /**
     * Crée la production et ses runs, de façon idempotente. Renvoie {@code production.id()} si elle est créée, sinon l'id
     * de la production déjà existante pour (chaîne, date, occurrence) : un rejeu après un délai dépassé est sans ambiguïté.
     * Met aussi à jour la dernière occurrence de (chaîne, date) et l'ensemble des productions actives de la chaîne.
     */
    long creerProduction(EtatProduction production, List<EtatRun> runs);

    /**
     * Comme {@link #creerProduction(EtatProduction, List)} avec la place de chaque run dans le graphe (clé : id du run). Un run
     * sans topologie est toujours évalué à sa fin ; l'implémentation par défaut l'ignore.
     */
    default long creerProduction(EtatProduction production, List<EtatRun> runs, java.util.Map<Long, Topologie> topologie) {
        return creerProduction(production, runs);
    }

    /**
     * Runs d'une production pour l'évaluation : seuls les champs que l'évaluation lit (étape, job, type, statut, tentative, saut
     * de l'opérateur) sont renseignés ; les autres sont nuls. Beaucoup moins de données lues que {@link #runs}.
     */
    default List<EtatRun> runsPourEvaluation(long productionId) {
        return runs(productionId);
    }

    /** Plus grande occurrence créée pour (chaîne, date) ; vide si aucune. */
    OptionalInt derniereOccurrence(long chaineId, LocalDate date);

    /** Id de la production créée pour (chaîne, date, occurrence) ; vide si aucune. */
    OptionalLong idProduction(long chaineId, LocalDate date, int occurrence);

    /** Nombre de productions actives (non terminales) de la chaîne. */
    long nombreProductionsActives(long chaineId);

    Optional<EtatProduction> production(long productionId);

    Optional<EtatRun> run(long productionId, long runId);

    /** Lit plusieurs runs d'un coup (un aller-retour pour le lot) ; même ordre que {@code refs}, vide si le run n'existe pas. */
    default List<Optional<EtatRun>> runsDe(List<RefRun> refs) {
        List<Optional<EtatRun>> res = new java.util.ArrayList<>(refs.size());
        for (RefRun r : refs) {
            res.add(run(r.productionId(), r.runId()));
        }
        return res;
    }

    /** Lit plusieurs productions d'un coup ; même ordre que {@code ids}, vide si la production n'existe pas. */
    default List<Optional<EtatProduction>> productionsDe(List<Long> ids) {
        List<Optional<EtatProduction>> res = new java.util.ArrayList<>(ids.size());
        for (long id : ids) {
            res.add(production(id));
        }
        return res;
    }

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

    /**
     * Réinscrit à évaluer, à partir de {@code a}, celles des productions données qui sont ACTIVES et absentes de la file
     * d'évaluation, en une opération atomique (une production terminée n'est jamais ressuscitée, un score existant jamais
     * touché). Renvoie les identifiants réinscrits.
     */
    List<Long> reinscrireAbsentes(java.util.Collection<Long> productionIds, Instant a);

    /**
     * Retire des index actifs (productions à évaluer, actives, actives de leur chaîne) celles des productions données qui y
     * figurent sans que leur production existe plus (hash perdu : flush partiel, perte de données) : sans cela, la chaîne
     * resterait comptée « active » pour toujours. Une production saine n'est jamais touchée. Renvoie les identifiants retirés.
     */
    List<Long> retirerFantomes(java.util.Collection<Long> productionIds);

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

    // ---- Échéances de suivi des runs (lot 6, #220)

    /**
     * Inscrit (ou déplace) des échéances de suivi des runs, membre {@link Echeance#membre()} -> instant. Le zset des retries
     * est distinct : un retry n'est jamais affamé par ces échéances.
     */
    void programmerEcheances(Map<String, Instant> echeances);

    /**
     * Retire et rend au plus {@code n} échéances de suivi échues (plus ancienne d'abord). Le retrait est atomique : un membre
     * n'est rendu qu'à UN appelant (retrait conditionnel), qui est seul à le traiter.
     */
    List<String> retirerEcheancesDues(Instant maintenant, int n);

    /** Échéances de suivi inscrites, dans l'ordre (lecture : tests et diagnostic). */
    List<String> echeancesProgrammees();

    /** Battement : l'instance est vivante jusqu'à {@code maintenant + ttlS}. Redis : clé avec TTL (l'horloge du serveur fait foi). */
    void battreInstance(String instance, int ttlS, Instant maintenant);

    boolean instanceVivante(String instance, Instant maintenant);

    /** Instances qui ont au moins un run {@code RUNNING} (index alimenté au démarrage, vidé à la fin ou à la remise en file). */
    List<String> instancesAvecRunsEnCours();

    /** Runs que l'index attribue à l'instance (peut contenir un membre périmé : vérifier l'état avant d'agir). */
    List<RefRun> runsEnCours(String instance);

    /** Retire un membre périmé de l'index d'une instance. */
    void retirerDeLIndex(String instance, RefRun ref);

    /** Verrou court nommé : vrai si {@code detenteur} l'obtient (ou le détient déjà) ; expire après {@code ttlMs}. */
    boolean prendreVerrou(String nom, String detenteur, long ttlMs);

    /** Rend le verrou, seulement s'il est détenu par {@code detenteur}. */
    void rendreVerrou(String nom, String detenteur);
    // ---- Ressources MUTEX et QUOTA (lot 8) ----

    /**
     * Script 1 de la réservation : prend TOUS les jetons du job pour ce run, ou aucun (tout ou rien, atomique, sans verrou
     * d'ordre). Idempotent : un run qui détient déjà ses jetons réussit sans rien reprendre. Refuse ({@code NON_ELIGIBLE}) un
     * run qui n'est ni {@code WAITING} ni en attente de ressource. {@code REFUSEE} décrit la première ressource (id croissant)
     * qui manque. La transition du run est le script 2 ({@link #preparerReserve}) ; si elle est perdue,
     * {@link #libererRessources} compense.
     */
    ResultatReservation reserverRessources(long productionId, long runId, List<BesoinRessource> besoins, Instant maintenant);

    /** Rend tous les jetons du run (compensation, fin, retry, TTL) ; renvoie le nombre de ressources rendues. Idempotent. */
    int libererRessources(long productionId, long runId);

    /**
     * Le run n'a pas pu réserver : {@code WAITING} (ou déjà en attente) -> {@code PENDING} avec le motif, inscrit dans
     * l'attente de la ressource bloquante au rang {@code score} (nul = rang mémorisé). Faux si le run est ailleurs (en file,
     * terminé, arrêté).
     */
    boolean mettreEnAttente(long productionId, long runId, long ressourceId, Long score, String motif);

    /**
     * Script 2 de la réservation : le run, qui détient ses jetons, passe {@code PENDING} et entre dans la file de prêts de son
     * type au rang {@code score} (nul = rang mémorisé) ; il sort des attentes et son motif est effacé. Faux (rien n'est modifié)
     * si le run ne détient pas ses jetons ou n'est ni {@code WAITING} ni en attente : l'appelant compense par
     * {@link #libererRessources}.
     */
    boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant);

    /** Runs en attente de la ressource, dans l'ordre de score (priorité, puis ancienneté), au plus n (lecture). */
    List<RefRun> enAttente(long ressourceId, int n);

    /** Retire une entrée périmée de l'attente d'une ressource (run arrêté, déjà réservé). */
    void retirerAttente(long ressourceId, RefRun run);

    /** Retire et renvoie au plus n runs dont le retry est échu et qui doivent réserver leurs ressources avant d'entrer en file. */
    List<RefRun> aReserver(int n);

    /** Retire et renvoie au plus n ressources dont des jetons ont été rendus depuis la dernière lecture (leurs attentes sont à réévaluer). */
    List<Long> ressourcesLiberees(int n);

    /**
     * Balayage : rend tous les jetons des runs terminaux, absents, en attente d'un retry, ou dont la réservation {@code PENDING}
     * (ni prise ni démarrée) dépasse le TTL de la ressource (le run repart alors en attente, hors file). Un run
     * {@code RUNNING} ou pris ne perd jamais son jeton. Renvoie le nombre de runs dont les jetons ont été rendus.
     */
    int balayerRessources(Instant maintenant);

    /** Remet un run dans les retries à réserver (reprise après un échec de traitement). */
    void reinscrireAReserver(RefRun run);

    /** Signale de nouveau une ressource libérée (ses attentes seront réévaluées). */
    void signalerRessource(long ressourceId);

    /** Quantité utilisée d'une ressource (lecture : tests et diagnostic). */
    int ressourceUtilisee(long ressourceId);

    /** Version de libération des jetons (plusieurs shards : croît à chaque libération sur le coordinateur ; sinon 0, sans objet). */
    default long versionLiberations() {
        return 0;
    }

    /** Version de libération de chaque ressource (plusieurs shards : coordinateur ; sinon des zéros, sans objet). */
    default List<Long> versionsLiberations(List<Long> ressources) {
        return ressources.stream().map(r -> 0L).toList();
    }

    /** Ressources dont des runs de ce shard attendent un jeton (plusieurs shards : réveil par version ; sinon vide, sans objet). */
    default List<Long> ressourcesEnAttente() {
        return List.of();
    }
    // ---- Lot 7 : liens entre applications et sous-chaînes ----

    /**
     * Inscrit la production dans l'index des dépendantes de (chaîne source, date) : la clôture d'une production de cette
     * chaîne pour cette date la réinscrira parmi les productions à évaluer. Idempotent.
     */
    void inscrireDependante(long productionId, long chaineSourceId, LocalDate date);

    /** Retire la production de l'index des dépendantes de (chaîne source, date). */
    void retirerDependante(long productionId, long chaineSourceId, LocalDate date);

    /** Productions inscrites dans l'index des dépendantes de (chaîne source, date) (lecture : tests et diagnostic). */
    Set<Long> dependantes(long chaineSourceId, LocalDate date);

    /**
     * Référence de sortie d'un run (ex. {@code subchain:<id>}, jamais un contenu), conservée après la fin du run ; vide si le
     * run n'en a jamais eu.
     */
    Optional<String> sortie(long productionId, long runId);

    /**
     * Un run SUB_CHAIN (création ou adoption) attend la fin de la production fille. Inscrit l'attendant ; renvoie vrai si la
     * fille est DÉJÀ close (elle est alors aussi ajoutée aux filles à conclure : rien ne se perd si l'appelant s'arrête).
     */
    boolean attendreFille(long filleId, Attendant attendant);

    /** Attendants inscrits pour la fille. */
    List<Attendant> attendants(long filleId);

    /** Retire l'attendant ; la fille quitte les filles à conclure quand il n'en reste aucun. */
    void retirerAttendant(long filleId, Attendant attendant);

    /** Filles closes qui ont encore des attendants (filet de conclusion), au plus {@code n}. */
    List<Long> fillesAConclure(int n);

    /**
     * Rouvre une production {@code DONE_KO} ou {@code ABORTED} (nouvelle tentative de l'étape SUB_CHAIN qui l'a créée) :
     * production {@code RUNNING}, runs {@code DONE_KO}, {@code ABORTED} et {@code SKIPPED} de propagation remis {@code WAITING}
     * (tentative 0, fin, code et détails effacés ; {@code DONE_OK} et sauts opérateur conservés), erreur d'application
     * effacée, production réinscrite parmi les actives et à évaluer. Faux si la production est inconnue ou pas en échec.
     */
    boolean reouvrirProduction(long productionId, Instant maintenant);

    /**
     * Lecture en bloc (écrans et métriques) : les productions présentes dans le magasin (actives, ou terminées et pas encore
     * purgées par l'archive) avec leurs runs, triées par id. {@code chaines} non vide restreint aux productions de ces
     * chaînes ; vide = toutes. Lecture seule : aucune écriture, aucun événement.
     */
    List<ProductionLue> lireProductions(Set<Long> chaines);

    /** Lecture d'une production et de ses runs (comme {@link #lireProductions}) ; vide si elle n'est pas dans le magasin. */
    Optional<ProductionLue> lireProduction(long productionId);

    /**
     * Lit les événements publiés après l'identifiant donné ("0" = depuis le début), au plus n. Avec plusieurs shards la façade
     * refuse : les curseurs sont par shard, on lit {@code pourShard(i).evenements(...)}.
     */
    List<Evenement> evenements(String apres, int n);

    // ---- Actions opérateur (lot 12) ----

    /**
     * Action d'opérateur sur un run, atomique. Le run sort du circuit d'exécution s'il n'y reste pas (file de prêts, prise, échéance
     * de retry, correspondance run -> production, place K8S) ; les runs remis en jeu réinscrivent la production à évaluer.
     * {@code cible} ne sert qu'à {@link ActionRun#DEFINIR}. {@code trace} (jamais de secret) est ajoutée aux détails, bornée à
     * {@link EtatRun#DETAILS_MAX} (fin conservée) ; pour {@code DEFINIR} elle est placée en tête.
     */
    default ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace,
                                      Instant maintenant) {
        return agirSurRun(productionId, runId, action, cible, trace, maintenant, null);
    }

    /**
     * Même action, refusée ({@code STATUT_REFUSE}, rien n'est modifié) si {@code attendu} est non nul et diffère du statut du run
     * au moment du script : l'opérateur n'agit que sur l'état qu'il a vu.
     */
    ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace, Instant maintenant,
                              RunStatus attendu);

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
    /** Identifiant du dernier événement du flux ({@code "0-0"} s'il est vide) : point de départ d'une lecture « à partir de maintenant ». */
    String finDuFlux();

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

    /** Accuse réception de plusieurs demandes (un seul aller-retour par groupe d'entrées quand le magasin le permet). */
    default void acquitterArchivages(java.util.Collection<String> entreeIds) {
        entreeIds.forEach(this::acquitterArchivage);
    }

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
        for (Map.Entry<String, String> champ : champs.entrySet()) {
            if (!CHAMPS_AUTORISES.contains(champ.getKey())) {
                throw new IllegalArgumentException("Champ refusé dans le magasin d'exécution : " + champ.getKey());
            }
            if ("details".equals(champ.getKey()) && champ.getValue() != null && champ.getValue().length() > EtatRun.DETAILS_MAX) {
                throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
            }
        }
    }

    /** Runs prêts en file par type (hors AGENT, remis par file d'agent) : lecture O(types), sans parcourir les productions. */
    java.util.Map<JobType, Long> enFile();

    /** Runs {@code RUNNING} de toutes les instances (taille des index d'instance) : lecture O(instances). */
    long enCoursTotal();

    /** Productions actives (non terminées) : lecture O(1). */
    long productionsActives();

    /**
     * Parcours paginé des productions actives. {@code curseur} vaut {@code "0"} au début ; le curseur renvoyé vaut {@code "0"}
     * quand le parcours est terminé. {@code n} est une indication de taille de page.
     *
     * <p>Garanties faibles (ZSCAN) : un identifiant peut être rendu deux fois d'une page à l'autre, et des identifiants peuvent
     * disparaître (production terminée) pendant le parcours. L'appelant doit tolérer les deux : le filet de réévaluation est
     * idempotent.
     */
    PageProductions productionsActives(String curseur, int n);
}
