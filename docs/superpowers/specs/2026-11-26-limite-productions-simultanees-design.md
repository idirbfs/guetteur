# Limite de productions simultanées par application (#256)

> Livraison en deux temps : d'abord les deux filets de reprise (prérequis), puis la limite.

## Intention et pourquoi

Un déclencheur CYCLIC crée une production à chaque créneau. Aujourd'hui le créneau est **ignoré** tant qu'une production de la
chaîne est active (comme VTOM). Pour des essais de charge, nous avons ajouté l'option booléenne
`scheduler.creneaux.chevauchement-cyclique` (#255) : sans aucune borne, un seul épisode de saturation du moteur laisse un arriéré
qui continue de se nourrir lui-même (essai du 2026-11-26 : 162 000 productions actives, 530 000 runs `RUNNING`, Redis plein, moteur à
l'arrêt).

On remplace ce booléen par une **limite chiffrée de productions simultanées par application** (le code appelle encore `Chain`),
pilotée par l'administrateur à chaud.

## Objectifs

- Une application ne peut jamais avoir plus de *N* productions `PENDING`/`RUNNING` en même temps du fait de ses créneaux cycliques.
- *N* est choisi par celui qui peut écrire sur l'application (**1 par défaut**), borné par un **plafond** que seul l'administrateur
  fixe.
- Le plafond est **global**, avec des **dérogations** saisies par l'administrateur pour un **environnement** ou une **application**
  (valeur libre : elle peut relever ou abaisser le plafond de sa portée).
- Tout se règle **sans redémarrer** (effet en quelques secondes sur toutes les répliques).
- L'utilisateur voit sa limite (choisie, plafond applicable, limite effective) **dans l'API**.

## Hors périmètre

- Aucune interface (API seulement).
- Aucune limite par job.
- Pas de file d'attente : une limite atteinte **ignore** le créneau (compté dans `scheduler_cycles_sautes_total`), comme aujourd'hui.
- Les productions CRON, MANUAL, WEBHOOK (idempotentes par date) et les productions filles de SUB_CHAIN ne sont pas concernées.
- **Pas de protection globale du moteur** : la somme des limites de toutes les applications peut dépasser sa capacité
  (≈ 150 000 fins/min mesurées). La limite par application évite l'emballement d'une application, pas la surcharge
  de l'ensemble. À traiter à part si besoin (contre-pression sur le retard de démarrage).

## Prérequis : deux filets de reprise dans le moteur Redis

Constat (essai du 2026-11-26, nœud en `MemoryPressure`, Redis plein puis rechargé) : 8 690 productions et 2 774 runs sont restés
figés plus d'une heure. Deux défauts, qu'une limite par application rendrait graves (une production orpheline garde sa chaîne
« active » pour toujours, donc tous ses créneaux seraient ignorés) :

1. **Signal d'évaluation perdu.** La mise en file `aEvaluer` d'une production peut être perdue (écriture refusée, shard
   rechargé). Rien ne la réévalue : ses runs `WAITING` restent bloqués alors que leurs prérequis sont finis. Remettre la
   production dans la file suffit à la débloquer (vérifié sur 8 690 productions).
2. **Run d'une instance morte sans échéance.** Un run SIMULE (ou tout run suivi par poll) lancé par un pod évincé n'est repris
   par personne : son minuteur est mort avec lui et son échéance de timeout n'a pas été enregistrée. L'entretien actuel
   (`EntretienMoteur.balayerOrphelins`) ne réconcilie que les runs qui tiennent un thread de la JVM morte et ignore les types
   sondés.

Comportement voulu (réglages dans `scheduler.moteur.*`, documentés dans `application.properties`) :

- **Réévaluation de sécurité** : toute production active est réévaluée au moins toutes les `reevaluation-securite-s` (300 par
  défaut), par shard et par lots bornés, sans jamais écraser un signal plus proche (`ZADD NX`). Elle ne s'exécute que pour les
  productions absentes de la file ; la charge ajoutée est bornée (`reevaluation-lot`, 2 000 par passage).
- **Reprise d'une instance morte** : un run `RUNNING` dont l'instance n'a plus de battement et qui n'a pas d'échéance reçoit une
  échéance de timeout immédiate ; la voie existante de timeout le conclut (retry si le job le permet, sinon échec avec le motif
  « instance arrêtée »). Un type jamais réconcilié (AGENT en attente sans fin, K8S_JOB, SUB_CHAIN) reste sondé par la
  réévaluation de sécurité.
- Compteur `scheduler_moteur_orphelins_total{motif="reevaluation"|"instance_morte"}` (motif existant `instance_morte` conservé).

Tests : une production active sortie de la file est réévaluée et progresse ; un run `RUNNING` d'une instance sans battement et
sans échéance est conclu ; un run d'une instance vivante n'est jamais touché ; tests Redis gardés par `-Dtest.redis.url` comme le
reste du moteur.

## Modèle

```
plafond(application) = dérogation de l'application
                       sinon dérogation de son environnement
                       sinon plafond global
limite effective     = min(valeur choisie par l'application, plafond(application))
```

- Plafond global initial : **1** (migration). Avec 1 partout, le comportement est **identique à aujourd'hui** : rien ne change tant
  que l'administrateur n'a rien relevé.
- Valeur choisie par l'application : colonne `chain.max_productions_simultanees`, entier ≥ 1, défaut 1.
- Valeurs permises : 1 à 1 000 (plafonds et valeurs choisies).
- Si l'administrateur **abaisse** un plafond sous une valeur déjà choisie, la limite effective baisse tout de suite ; la valeur
  choisie n'est pas réécrite (elle redevient active si le plafond remonte). Écrire une valeur choisie au-dessus du plafond applicable
  est refusé (400, message avec le plafond).

## Approches étudiées

| | Stockage | Modification à chaud | Retenue |
|---|---|---|---|
| **A** | Tables PostgreSQL + colonne sur la chaîne, lues par un cache court | Oui, ≤ quelques secondes | **Oui** (choix du propriétaire) |
| B | Redis | Oui, instantanée | Non : un `flushdb` efface les réglages |

Raison : PostgreSQL est la source de vérité (survit à un vidage de Redis, auditable) et le projet a déjà un motif équivalent
(`securite_version`, cache invalidé par version).

## Conception

**Données** (migration `V49__limite_productions.sql`, compatible H2 et PostgreSQL) :

- `chain.max_productions_simultanees integer not null default 1`.
- `limite_productions` : `id`, `portee` (`GLOBAL` | `ENVIRONNEMENT` | `APPLICATION`), `environment_id` (nullable, FK
  `ON DELETE CASCADE`), `chain_id` (nullable, FK `ON DELETE CASCADE`), `plafond integer not null` (1..1000), `modifie_par`,
  `modifie_le`. Contrainte : exactement une portée renseignée ; unicité par portée. Ligne `GLOBAL` insérée avec plafond 1.

**Service `LimitesProductions`** : charge toutes les lignes en mémoire (quelques milliers au plus), rafraîchies toutes les
`scheduler.limites.cache-ms` (5 000 par défaut, nouvelle propriété documentée dans `application.properties`) et immédiatement sur la
réplique qui reçoit une écriture. Expose `plafond(chaine)` et `effective(chaine)`.

**Contrôle** : dans `TriggerScheduler.createProductionIfAbsent`, pour un créneau CYCLIC où une production existe déjà, on compare le
**nombre de productions actives** de la chaîne à la limite effective. La chaîne est déjà verrouillée (`lockById`) à cet endroit : la
borne est donc stricte même avec deux répliques. Le comportement existant est conservé (créneau à venir : réévalué à son heure, pas
compté ; créneau échu : compté dans `scheduler_cycles_sautes_total`). Le nombre de productions actives remplace le booléen
`RegistreProductions.chaineActive` par `nombreActives(chaineId)` : Redis = cardinalité de l'index des actives de la chaîne (déjà
tenu à jour) plus le décompte PostgreSQL `PENDING`/`RUNNING` (comme `chaineActive` aujourd'hui) ; PostgreSQL = ce décompte.

**Suppression de l'option `scheduler.creneaux.chevauchement-cyclique`** (propriété, ligne de `application.properties`, variable du
Deployment, `CycliqueChevauchementTest`) : remplacée par le test de limite (voir Tests).

**API** (double préfixe `/api/v1/…` et `/api/…`) :

- `GET /admin/limites` (droit `GLOBAL:ADMINISTRATION:READ`) : `{global, environnements:[{code, plafond}], applications:[{id, nom,
  plafond}]}`.
- `PUT /admin/limites/global` `{plafond}`, `PUT|DELETE /admin/limites/environnements/{code}`, `PUT|DELETE
  /admin/limites/applications/{id}` (droit `GLOBAL:ADMINISTRATION:WRITE`). DELETE supprime la dérogation (retour au plafond de la portée
  supérieure) ; le plafond global ne se supprime pas.
- `PUT /chains/{id}` accepte `maxProductionsSimultanees` (absent = inchangé), droit `CHAINE:WRITE`, validé ≤ plafond applicable. Ce
  champ ne fait pas partie de la conception publiée : ni `chain.version`, ni proposition, ni MEP.
- `GET /chains` et `GET /chains/{id}` ajoutent `limiteProductions : {choisie, plafond, effective}` (lecture seule, calculé).

**Audit** : `UPDATE_LIMITE_PRODUCTIONS` (cible `environment <id>`, `chain <id>` ou `global`) avec ancienne et nouvelle valeur ;
jamais d'autre donnée.

**Compatibilité** : les liens entre applications (production de B créée avec celle de A) ne sont pas limités (ils suivent leur
source). Une application supprimée ou un environnement supprimé emporte ses dérogations (cascade).

## Tests

- Résolution du plafond (application > environnement > global) et de la limite effective, dont l'abaissement après coup.
- `TriggerScheduler` : limite 1 = comportement actuel (`CycliqueOccurrencesTest` inchangé) ; limite 3 : trois productions
  simultanées créées, la quatrième ignorée et comptée ; créneau à venir non compté.
- API : droits (administration lecture/écriture, `CHAINE:WRITE`), refus d'une valeur au-dessus du plafond, DELETE de dérogation,
  champ `limiteProductions` dans les lectures, audit écrit.
- Cache : une écriture est visible sur la réplique locale tout de suite et sur une autre après `cache-ms`.
- Migration : ligne globale à 1, valeur par défaut 1, cascade (H2 et PostgreSQL, comme `MigrationHierarchiePostgresTest`).

## À la charge du constructeur

Nommage exact des champs JSON (en français, cohérent avec l'existant), forme du cache (verrou, rafraîchissement paresseux ou
planifié), requêtes de décompte.

## Choix de ma part (à valider avec le document)

- Plafond global initial à 1 et bornes 1 à 1 000.
- Cache de 5 s plutôt qu'un événement de diffusion entre répliques.
- La valeur d'une application se règle comme son nom ou sa description (`PUT /chains/{id}`), sans passer par la publication de
  conception.
- L'option booléenne `chevauchement-cyclique` disparaît (pas de période de transition : elle n'a servi qu'aux essais).
