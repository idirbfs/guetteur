# Jalon 0 — Cadrage de l'ordonnanceur APP0000

**Statut : acté.** Ce document est le contrat du moteur. Toute évolution de code qui le contredit doit d'abord faire évoluer ce document (commit dédié + review). Il annule la conception « cron seul » : **le cron déclenche, le calendrier filtre, et le calendrier est matérialisé en table de dates.** Assumé.

---

## 1. Décisions actées

| # | Décision | Conséquence |
|---|---|---|
| D1 | **Le cron déclenche, le calendrier filtre.** | Un créneau manqué pour cause de jour fermé n'est *ni rattrapé ni rejoué* : la production pour la date est portée par un créneau ultérieur donnant lieu à la même `business_date`. |
| D2 | **Calendrier matérialisé en table de dates** (pas de règles réévaluées à chaque tick). | `calendar_opening(calendar_id, jour, état, label)` pré-générée pour [N-1, N+1]. Le moteur ne calcule plus : il lit. Le planning J+N lit la même table. |
| D3 | **La `business_date` (ex-date de production) est un attribut logique**, calculée une seule fois par créneau, stockée, jamais recalculée. | Le calcul (offset + recul sur jour fermé) est fait par le déclencheur au moment du tirage, pas par le moteur ensuite. |
| D4 | **Sémantique at-least-once avec bornes** : une exécution peut être rejouée après incident, mais uniquement selon le `catch_up_policy` du trigger, dans une fenêtre bornée. | Pas de boucle infinie de rattrapage ; fenêtre `catchup_lookback_hours` (48 h par défaut). |
| D5 | **Idempotence de production** : une seule production par (chaîne, `business_date`). | Contrainte `UNIQUE(chain_id, business_date)` en base — déjà en place. |
| D6 | **Tout ce que fait l'UI a un pendant API.** L'UI n'est jamais une source de vérité. | L'UI existante est un client ; les nouvelles fonctions arrivent API-first. |
| D7 | **Horloge injectée (`Clock`)** dans tout calcul de temps. | Tick, retries, rattrapage et planning reproductibles en test. |

---

## 2. Statuts et transitions autorisées

### 2.1 Production

```
PENDING ──▶ RUNNING ──▶ DONE_OK
   │           └──────▶ DONE_KO
   └──────────▶ ABORTED
```

| De | Vers | Qui | Condition |
|---|---|---|---|
| PENDING | RUNNING | moteur (réconcilie) | au moins un run dispatché |
| RUNNING | DONE_OK / DONE_KO | moteur (réconcilie) | tous les runs dans un état terminal |
| PENDING / RUNNING | ABORTED | opérateur | toutes les productions actives du run sont stoppées |
| DONE_OK / DONE_KO / ABORTED | PENDING | opérateur (relance complète) | ligne d'audit écrite dans la même transaction |

Toute transition non listée est un bug : le moteur la **rejette** (pas d'écrasement silencieux), avec entrée d'audit.

### 2.2 Run

```
WAITING ──▶ PENDING ──▶ RUNNING ──▶ DONE_OK / DONE_KO
   │            ▲   │
   │            │   └─────▶ PENDING (retry différé, next_attempt_at)
   │            └──── HELD ◀── (maintien opérateur, WAITING/PENDING uniquement)
   └──▶ SKIPPED (prérequis non rempli)
RUNNING ──▶ ABORTED (opérateur : kill réel + clôture immédiate)
HELD ──▶ WAITING (libération)
```

Écriture du nouveau statut :
`UPDATE run SET status = :new WHERE id = :id AND status = :expected` —
transition en **compare-and-swap en SQL** (à introduire ; aujourd'hui écriture directe).
Audit dans la **même transaction** quand l'origine est opérateur.

---

## 3. `business_date` et `day_offset`

- **Définition** : la date logique de la production, lue par l'exploitation comme « pour quel
  jour de production cette exécution travaille » (classique J-1 : la nuit du 8 traite le volume du 7).
- **Résolution** : `business_date = dernier jour OUVERT du calendrier rattaché, ≤ (date_passage + day_offset)`.
  Recul maximal borné à 400 jours (erreur au-delà).
- **`day_offset`** : entier relatif du trigger (habituellement **-1**, 0 possible), borné à [-365, 0].
- **Trigger sans calendrier** : `business_date = date_passage + day_offset`, sans recul.
- La `business_date` est **définitive après création** de la production : une modification
  du calendrier a posteriori ne requalifie pas une production existante
  (le cas est traité par l'évolution des calendriers, jalon 6).

---

## 4. DST (règles d'heure)

Référentiel : **Europe/Paris** (configurable `scheduler.timezone`), stockage en UTC.

| Cas | Règle |
|---|---|
| Heure sautée (2:00 → 3:00, printemps) | Un cron `0 2 * * *` correspond à 02:30 le jour du saut : **le créneau part à la première expression réellement exprimable suivante** (03:00), jamais ignoré silencieusement. |
| Heure doublée (3:00 → 2:00, automne) | Le cron `0 2 * * *` se déclenche **deux fois**. La deuxième occurrence est traitée comme doublon : **même `business_date`**, donc pas de nouvelle production (D5). Log d'avertissement dans les deux cas. |
| Fenêtre cyclique (windowStartTime / windowEndTime) | Bornes exprimées en heure locale ; croisements avec heures sautées/doublées suivent les mêmes règles sur les occurrences réelles de LocalTime. |
| Calendriers | La table `calendar_opening` matérialise des **dates locales** (sans heure) : aucune problématique DST pour le calendrier lui-même. |

Génération des créneaux futurs : depuis la bibliothèque de fuseaux de l'image (tzdata au build).

---

## 5. Modèle d'erreur

Trois classes, portées sur le run (statut + `exit_code` + `details`) :

| Classe | Sens | Traitement |
|---|---|---|
| **Transitoire** | Échec environnemental prévisible (réseau, base indisponible, timeout, image pas encore tirée) | retry selon `retry_count` / `retry_delay_seconds` (backoff fixe) |
| **Permanent** | Échec métier ou configuration (`exit != 0` du script, payload JSON invalide, image absente, refus SSRF) | DONE_KO après épuisement des retries ; notification + alerte |
| **Opérateur** | ABORTED (arrêt volontaire, kill réel) | jamais retenté automatiquement : l'action est humaine, elle est journalisée et notifiée |

Conventions `exit_code` : code process natif ; **124** timeout ; **500** erreur d'orchestration ;
**409** « déjà en cours / adopté ». `details` porte la sortie (tronquée à 32 Ko).

Un crash de l'orchestrateur en pleine exécution est **transitoire** : la boucle de réconciliation
doit détecter un run RUNNING orphelin (artefact Job k8s disparu) en `max_reconciliation_minutes`,
et le traiter (KO ou kill) — jamais de run orphelin éternel.

---

## 6. Objectifs de service (SLO)

| Objectif | Cible | Mesure |
|---|---|---|
| **Retard de départ** (`started_at − scheduled_at`) | P50 ≤ tick (30 s) ; **P99 ≤ 3 min** | métrique dédiée `scheduler_run_start_delay_seconds` (à introduire) |
| **Reprise après panne** (pod tué en pleine production) | **≤ 2 ticks (≤ 90 s)** pour reprendre exactement là où la sémantique s'arrête (poll du Job k8s déjà créé ou re-dispatch) | test de chaos #1 (jalon 2) |
| **Rattrapage borné** | créneaux manqués pendant un arrêt : NONE, LATEST ou ALL, dans les 48 h (config) | test de chaos #2 |
| **Délai de visibilité** (run terminé → visible en API) | ≤ 5 s | Controller/Metrics — pas le moteur |
| Tick complet sous charge cible | < 15 s pour 500 runs actifs, DB < 80 % CPU | test de charge (jalon 5) |

Seuil d'alerte en production : **> 95 s sans tick ⇒ `SchedulerHeartbeatLost`** (déjà opérationnelle).

---

## 7. Matérialisation du calendrier (DDL proposé)

```sql
-- V4 (jalon 2) : matérialisation [N-1, N+1] par calendrier, régénération annuelle programmatique
CREATE TABLE calendar_opening (
    calendar_id BIGINT NOT NULL REFERENCES calendar(id),
    jour        DATE   NOT NULL,
    jour_etat   VARCHAR(8)  NOT NULL,  -- OPEN | CLOSED
    label       VARCHAR(128),
    updated_at  TIMESTAMP   NOT NULL,
    PRIMARY KEY (calendar_id, jour)
);
```

- La règle « jour non renseigné = ouvert » **disparaît** : la table contient **toutes** les dates
  de la fenêtre ; `OPEN` par défaut là où l'utilisateur n'a rien posé, `CLOSED` là où il a posé.
- `isOpen` / `previousOpenDay` / planning J+N deviennent des **lectures indexées** :
  zéro calcul résiduel, zéro interprétation fragile.
- La régénération est vérifiée à chaque 1er novembre (recopie sur [-365, +500]).
- Migration des données actuelles : recopie des jours fermés existants dans
  `calendar_opening`, puis complétion `OPEN` de toutes les dates manquantes de la fenêtre.

---

## 8. Invariants que le moteur promet (testés en chaos au jalon 2)

1. Impossible de créer une **production doublée** pour une même (chaîne, `business_date`) —
   la contrainte UNIQUE tient même en course et en rattrapage.
2. Tout run WAITING est débloqué dès que ses prérequis atteignent un état terminal
   (sauf HOLD/skip pré-moteur) — test : tuer le scheduler puis le redémarrer.
3. Un run RUNNING est **résolu** par son exécuteur, ou reconcilié en
   `max_reconciliation_minutes` : classé et traité (KO ou kill) — jamais orphelin éternel.
4. Toute écriture d'un statut interdit par un acteur externe est rejetée (CAS + audit).
5. Toute relance opérateur produit **exactement une** ligne d'audit — pas 0, pas 2.
6. Aucun compteur ne régresse : `runs_dispatched`, `productions_ko`, `runs_aborted`.

---

## 9. GAP entre le moteur actuel et ce cadrage

| Zone | Actuellement | À atteindre | Jalon |
|---|---|---|---|
| Transitions | écritures directes (pas de CAS) | CAS SQL + audit même transaction | 2 |
| Multi-instance | verrou JVM (`ReentrantLock` + `synchronized`) | lease de leader + **fencing** (un réplica perdant le lease ne peut plus écrire) | 2 puis 5 |
| Horloge | `Instant.now()` partout | `Clock` injecté | 2 |
| Runs orphelins (Job k8s disparu) | reste RUNNING (bug observé le 07/11 avec outputRef) | réconciliation bornée en `max_reconciliation_minutes` | 2 |
| Calendrier | évalué live à chaque tick | matérialisé `calendar_opening` (migration V4) | 2 — D2 |
| `business_date` | recalculée défensivement par le resolver | faite une fois au tirage, stockée définitivement | 0 (petit refactor) |
| Sécurité / rôles / OIDC | aucune auth | OIDC + rôles lecteur/opérateur/admin × application, `/api/v1` | 1 |
| Tests | H2 en mémoire | Testcontainers Postgres + chaos tests (kill pod, perte PG, Job k8s disparu) — **⚠ blocker CI : kaniko n'a pas de daemon Docker** | 1→2 |
| Dépendances DAG | ON_SUCCESS / ON_FAILURE / ALWAYS | + paramètres/variables, verrous de ressource, files/priorités, SSRF (HTTP en liste blanche) | 3 |
| Exploitation | rerun/hold/release/abort/audit/métriques/alertes/planning | + forçage en succès, saut de job, SLA (retard de départ, durée anormale), anti-bruit notifications, simulation férié | 4 |
| HA / données | 1 réplique, StatefulSet Postgres | CloudNativePG, sauvegardes continues + test de restauration, purge/partitionnement, test de charge | 5 |
| Versions / GitOps | définitions en base | versioning (run → version de définition), import/export YAML, promotion, CLI `schedctl` | 6 |

---

## 10. Trajectoire retenue

1. **Jalon 0.5 — pipeline** (avant tout nouveau code) : webhook Gitea→ArgoCD,
   cache kaniko, Application Argo versionnée dans Git. ~½ jour.
   Objectif : friction de déploiement ~zéro (plus de recréation d'Application ni de bot qui rattrape).
2. **Jalon 1 — socle et sécurité** : OIDC, rôles par application, `/api/v1`, OpenAPI ;
   Testcontainers (solution CI à trancher : job hors kaniko ou dinD). Sortie : un utilisateur sans droit ne peut ni lire, ni lancer un job d'une autre application.
3. **Jalon 2 — durcissement moteur** : transitions CAS, lease/fencing, `Clock` injecté,
   réconciliation des orphelins, migration V4 (calendriers matérialisés), catch-up borné,
   avec les **tests de chaos** du contrat. Sortie : tuer le scheduler en plein run,
   couper Postgres, perdre le watch k8s, supprimer un pod — **rien n'est perdu ni doublé**.
4. Jalon 3+ progressivement, moteur toujours vert : **chaque fonction part avec son test de chaos, ou ne part pas.**

---

*Acté le 2026-11-08. Toute modification passe par l'édition de ce fichier dans un commit dédié.*
