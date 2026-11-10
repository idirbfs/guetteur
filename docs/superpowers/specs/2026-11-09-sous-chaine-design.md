# Sous-chaîne : chaîner des applications entre elles

Date : 2026-11-09. Branche `feat/subchain` (partie de `feat/connexions`). Option « B » du handoff (§3 point 6).

## Intention

Une étape de chaîne peut **lancer la production d'une autre chaîne et attendre sa fin** : le succès (échec) de la
chaîne fille est le succès (l'échec) de l'étape. C'est le moyen de chaîner des applications entre elles sans
nouvelle logique de dépendance entre productions : tout repose sur le modèle existant (production, runs, DAG).

## Objectifs

- Nouveau `JobType.SUB_CHAIN`. Une étape SUB_CHAIN est une étape ordinaire dont le job est de ce type : l'éditeur
  et l'API de conception n'ont aucun contrat nouveau (`job.fields.type = "SUB_CHAIN"`, `taskPayload` JSON).
- L'exécuteur ne bloque aucun fil : `dispatch` crée ou adopte la production fille (quelques requêtes), `poll`
  relit son statut à chaque tick. Tout l'état est en base (`run.output_ref`, `production.parent_run_id`) :
  un redémarrage de l'orchestrateur ne perd rien.
- Aucun cycle, y compris indirect (A -> B -> A, A -> B -> C -> A) : refus à la conception, aux écrans hérités
  (jobs, étapes) et, en dernier filet, à l'exécution. Profondeur d'imbrication bornée.
- Reprise, forcer OK, abort, relance d'une étape : comportements définis ci-dessous.

## Non-objectifs

- Pas de dépendance directe entre chaînes (option A du handoff), pas de déclencheur « quand B est fini ».
- Pas de variables transmises du parent à la fille, pas de sortie de la fille réinjectée dans le parent.
- Pas de nouvelle route REST (les routes existantes et leur double mapping sont inchangés).
- Pas de drapeau de configuration : le type est interne au moteur.

## Contrat du payload

```json
{"chainId": 12, "offsetDays": 0}
{"chain": "chargement-nuit", "application": "DWH", "offsetDays": -1}
```

- Cible : soit `chainId` (stable), soit `chain` (nom) avec `application` (code ; défaut : application du job).
  Un nom porté par plusieurs chaînes de l'application est refusé (ambigu). Les deux formes ensemble, ou aucune,
  sont refusées. Tout champ inconnu est refusé (faute de frappe visible dès la conception).
- `offsetDays` : décalage entier, défaut 0, borné à [-366, 366].
- Pas de rendu `{{VARIABLE}}` : la cible doit être connue statiquement pour détecter les cycles.

## Décisions de l'implémenteur

1. **Date de production de la fille** = date de production de la production parente + `offsetDays`
   (défaut : la même date). C'est la « date de traitement » métier qui se propage dans toute la cascade ; la date
   réelle du lancement n'intervient pas. Aucun recalage sur un calendrier : la date est demandée explicitement
   par l'étape, les calendriers ne filtrent que les créneaux des déclencheurs.
2. **Production déjà existante** (unicité chaîne + date) :

   | Production cible        | Comportement                                                                              |
   |-------------------------|-------------------------------------------------------------------------------------------|
   | absente                 | créée (`PENDING`, `parent_run_id` = run parent), une production par étape active          |
   | `PENDING` / `RUNNING`   | adoptée : l'étape attend sa fin (elle a été lancée par ailleurs : déclencheur, autre parent) |
   | `DONE_OK`               | adoptée : l'étape est tout de suite `DONE_OK` (ne rien rejouer, idempotence)              |
   | `DONE_KO` / `ABORTED`   | **reprise** de la fille (runs en échec remis en `WAITING`, `DONE_OK` conservés) si elle a été créée par CETTE étape de CETTE production parente ; sinon échec de l'étape (on ne reprend pas ce qui appartient à autrui) |

   « Créée par cette étape » = `parent_run_id` désigne un run de la même production parente et de la même étape
   (robuste à `rerunRun`, qui crée un nouveau run). Conséquence documentée : relancer **toute** la production
   parente ne rejoue pas une fille déjà `DONE_OK`. Une fille sans aucune étape active est refusée.
3. **Application / ACL** : la cible peut appartenir à une autre application (c'est le but). À la conception, le
   droit d'opérer sur l'application cible est exigé de l'auteur ; une cible inconnue ou non autorisée donne le
   même message (pas de sondage d'existence). À l'exécution le moteur agit en son nom propre (comme pour un
   déclencheur) : le droit n'est pas réévalué.
4. **Cycles** : graphe chaîne -> chaîne cible sur les étapes actives de type SUB_CHAIN. Une écriture de graphe
   (conception, job, étape) prend le verrou `subchain_lock` (une ligne, ordre : verrou de chaîne, puis ce verrou,
   puis jobs) : deux publications simultanées qui fermeraient ensemble un cycle sont sérialisées. À l'exécution, le
   même contrôle est rejoué sur l'état courant (filet contre un contournement) et refuse le lancement.
5. **Profondeur** : plus long chemin du graphe passant par la chaîne <= `scheduler.subchain.max-depth` (défaut 5
   arcs). Même contrôle à la conception et à l'exécution.
6. **Échecs** : fille `DONE_KO` -> étape en échec avec les tentatives du job (une nouvelle tentative reprend la
   fille). Fille `ABORTED` -> étape `DONE_KO` sans nouvelle tentative (décision d'un opérateur). Payload invalide,
   cible disparue, cycle, profondeur : `DONE_KO` immédiat, sans tentative (déterministe).
7. **Délai** : `timeoutSeconds` n'est pas appliqué à une étape SUB_CHAIN (la durée est celle de la fille, bornée
   par les délais de ses propres étapes). `reconcileOrphans` ignore les runs SUB_CHAIN (leur état est en base).
8. **Abort** de l'étape parente (`abortRun`, `abortProduction`) : propagé à la fille **si elle a été créée par
   cette étape** (même transaction, audit de la fille par `OperatorService.abortProduction`). Une fille adoptée
   n'est jamais arrêtée par le parent. Abort direct de la fille : l'étape parente passe `DONE_KO` au tick suivant.
9. **Forcer OK** d'une étape SUB_CHAIN : l'étape est `DONE_OK`, la fille n'est pas touchée.
10. **Reprise du parent** (`resumeProduction`) : l'étape repart, voir tableau (reprise de la fille).
11. **Latence** : la fille est traitée au tick suivant sa création ; le parent voit sa fin au tick suivant. Un
    niveau d'imbrication coûte au plus un tick.
12. **Conception** : `ChainDesignValidator` valide chaque étape SUB_CHAIN (`job.taskPayload` : payload, cible
    existante et autorisée, cycle, profondeur) avec des problèmes `{ref, field, message}`, y compris pour un job
    partagé modifié (les autres chaînes qui l'utilisent sont contrôlées). L'instantané `chain_version` contient le
    payload (références de chaînes, rien de sensible) ; l'audit ne contient jamais de payload.

13. **Validation stricte** : à la publication, toute étape SUB_CHAIN du corps est contrôlée, y compris un job existant
    utilisé tel quel (cible disparue, droit manquant sur l'application cible) : l'étape échouerait à l'exécution.
    Nouvel essai d'une étape : le lien vers la fille de l'essai précédent est effacé avant le passage en `RUNNING`
    (un arrêt entre les deux ne fait jamais relire une fille périmée ; le poll relance).

## Migration V11

`production.parent_run_id` (FK `run`, `ON DELETE SET NULL`) et la table à une ligne `subchain_lock`.

## Limites connues

- Pas de variable transmise, pas de calendrier de la cible, pas de réexécution de la fille par `rerunProduction`.
- Un cycle introduit par un contournement (SQL direct) n'est refusé qu'à l'exécution.
- `TriggerScheduler.createProductionIfAbsent` et la création de la fille dupliquent la création des runs
  (volontairement non refactorée : fichier partagé avec d'autres branches).
