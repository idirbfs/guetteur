# Plan — Ordonnanceur d'exploitation style VTOM (APP0000)

> **Ce plan est remplacé par `docs/CADRAGE-JALON0.md`** (cadrage acté, jalon 0) : la suite
> se pilote à partir de ce dernier, avec la trajectoire : Jalon 0.5 (pipeline) → Jalon 1
> (sécurité, /api/v1) → Jalon 2 (durcissement moteur) → 3+ (orchestration, exploitation riche).
>
> Le texte historique ci-dessous est conservé comme référence des jalons «گو幕墙» livrés
> via la version initiale (Jalon 1..4 de la V0, en place aujourd'hui : API, moteur, UI,
> actions opérateur, audit, métriques/alertes Grafana).

---

# Historique — plan V0 (livré)

## 1. Vision

Remplacer le code de test actuel par un **ordonnanceur de production** inspiré de Visual TOM (VTOM) :

- définition de **jobs** et de **chaînes** (DAG avec dépendances succès/échec),
- **calendriers d'exploitation** annuels (jours ouvrés, fériés, exclusions, calendriers exclusifs/composés),
- **date de production** logique (par ex. J‑1) avec **rattrapage** après incident,
- déclenchement par **cron** et par **cycles** (toutes les N minutes/heures, fenêtres de temps),
- exécution mixte : **Jobs Kubernetes**, **commandes shell**, **appels HTTP**,
- **interface web** de pilotage : planning, calendriers visuels, suivi des productions.

## 2. Stack technique (livrée)

Java 21 / Spring Boot 3.4, PostgreSQL + Flyway, moteur maison (tick 30 s + verrou),
Fabric8 Kubernetes Client, Thymeleaf-free — l'UI est un Angular 21 servi par nginx qui
proxyfie /api vers le backend (repo `nodejs/APP0000-UI`).

## 3. Modèle de données (livré, migrations V1..V4)

application, environment, job, chain, chain_step, chain_dependency, calendar, calendar_day,
job_trigger, production, run, audit_log, application_acl.

## 4. Comportements livrés

Tick 30 s (calcul créneaux CRON/CYCLIC, filtrage calendrier, business_date J-N, rattrapage
NONE/LATEST/ALL), machine à états WAITING→PENDING→RUNNING→DONE_OK/KO/SKIPPED, deps DAG,
3 exécuteurs (SHELL /bin/sh, HTTP, K8S_JOB w/ RBAC), retries différés, timeouts,
actions opérateur (rerun/hold/release/abort kill réel), audit, métriques Prometheus,
PrometheusRule (heartbeat + productions KO), notifications webhook (configurable), planning J+N,
UI 7 écrans (Production/Planning/Jobs/Chaînes/Calendriers/Déclencheurs/Historique+audit).

## 5. Jalons historiques (coché = livré)

### Jalon 1 ✅ socle API
Schéma complet flyway, entités/repositories, CRUD REST (graphs + étapes + deps +
calendriers annuels + triggers), Postgres déployé (StatefulSet + PVC), déploiement ArgoCD.

### Jalon 2 ✅ moteur
Tick, machine à états, DAG, exécution K8S_JOB/SHELL/HTTP, retries, verrou de tick,
date de production + rattrapage, lancement manuel `POST /api/v1/triggers/{id}/fire`.

### Jalon 3 ✅ UI (7 écrans)

### Jalon 4 ✅ exploitation
Actions opérateur + reminders dans l'UI, audit, webhook configurable,
métriques + PrometheusRule (heartbeat, KO), dashboard Grafana provisionné.

---

## 6. Point de passage livré (suite au cadrage)

- **Jalon 0.5 — pipeline** : webhook Gitea→ArgoCD (2 repos), cache kaniko,
  Application Argo versionnée dans Git, `concurrency` sur deploy.
- **Jalon 1 — sécurité /api/v1** : OIDC resource server prêt (claims `roles`+`apps`),
  rôles admin/operator/reader, études par application + filtrage des listes,
  JwtDecoder non-signé en mode homelab, OpenAPI Springdoc, tests du critère de sortie (`AclSecurityTest`).
  *Reste pour clôturer le jalon 1* : activer OIDC en prod via Keycloak
  (`scheduler.security.enabled=true` + issuer-uri), Testcontainers/CI (kaniko blocker).
