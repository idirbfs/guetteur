# Jalon 5 : rétention des données et haute disponibilité (lot F)

## 1. Rétention

**Choix** : une tâche `PurgeRetention` sur son propre thread daemon (jamais le pool `@Scheduled`, qui est mono-thread et
partagé avec le tick). Elle ne tourne que sur la réplique qui détient le lease moteur
(`LeaseService.acquireEngineTick`). Toutes les suppressions sont en SQL (JDBC) par lots bornés
(`scheduler.retention.lot-taille`, 500), une petite transaction par lot, pause entre lots, au plus
`max-lots-par-passage` lots par catégorie et par passage (le passage suivant reprend).

| Catégorie | Règle | Réglage (jours, défaut) |
|---|---|---|
| Productions | `DONE_OK`/`DONE_KO`/`ABORTED`/`SKIPPED` terminées avant le seuil, runs compris. Jamais `PENDING`/`RUNNING`. | `productions-jours` 90 |
| Sorties | `run.output_ref` remis à NULL (sauf références de sous-chaîne `subchain:`) | `logs-jours` 30 |
| Audit | `audit_log.ts` avant le seuil | `audit-jours` 365 |
| Propositions | `chain_proposal` décidées (`PUBLISHED`/`WITHDRAWN`/`REJECTED`) avant le seuil | `propositions-jours` 180 |

Valeur <= 0 : catégorie conservée sans limite. `productions-jours` est plancher à 7 jours (le rattrapage regarde 48 h :
une production purgée ne doit jamais être régénérée). Hors périmètre : `chain_version` (historique immuable),
`realtime_event` (déjà purgée par `RelaisOutbox`, toutes les minutes), `agent_ordre_en_attente` (ordres vivants).

Clés étrangères : seules `run.production_id` (supprimé avant la production) et `production.parent_run_id`
(`ON DELETE SET NULL`) pointent vers ces tables. Le statut est revérifié dans la même transaction que la suppression.
Un lot en échec (FK ajoutée par une autre branche, verrou) est annulé et compté en erreur, la catégorie s'arrête.

**V29** : index `run(ended_at)`, `production(ended_at)`, `production(parent_run_id)` (sans lui, chaque suppression de
run balaie `production` pour la FK), `chain_proposal(created_at)`, et table `retention_passage` (historique des passages,
lu par `GET /admin/retention` : « dernier passage » vrai quelle que soit la réplique). `IF NOT EXISTS`, sans effet sur les
données existantes.

**API** (double mapping, droit global ADMINISTRATION) : `GET /admin/retention` (réglages + dernier passage, lecture),
`POST /admin/retention/run` (passage immédiat synchrone, écriture, audit `PURGE_RETENTION` sans autre détail que des
compteurs ; 409 si un passage tourne déjà sur cette réplique). Métriques :
`scheduler_retention_purged_total{categorie}`, `scheduler_retention_errors_total`, `scheduler_retention_duration_seconds`.

## 2. Deux répliques

Audit de ce qui doit être unique (voir RUNBOOK « Deux répliques ») : tick, tick rapide, dépassements de durée, réconciliation,
surveillance des agents sous le lease ; purge sous le lease (nouveau). Sans état ou idempotent sur chaque réplique : outbox
temps réel (lecture par réplique, purge par DELETE idempotent), remise aux agents (agents de CETTE réplique, CAS SQL), watch K8s
(réveil seulement, l'avancement exige le lease), matérialisation des calendriers au démarrage (idempotente ; conflit
d'insertion éventuel journalisé et ignoré), métriques (par instance). `scheduler.realtime.outbox-enabled=true` par défaut
(application.properties) : rien à ajouter en prod. Pas d'affinité de session : REST sans état (JWT), WebSocket épinglé par
connexion TCP, fan-out par l'outbox.

K8s : `replicas: 2`, `RollingUpdate` (surge 1, indisponible 0), `PodDisruptionBudget` minAvailable 1, anti-affinité douce par nœud,
arrêt en douceur (`server.shutdown=graceful`, `preStop`).

## 3. PostgreSQL HA (CloudNativePG)

Manifestes dans `k8s/cnpg/` (sous-répertoire non lu par l'application Argo CD, qui ne synchronise pas `k8s` récursivement) ;
procédure de migration, bascule de `DB_URL` et retour arrière dans le RUNBOOK. Rien n'est appliqué au cluster.
