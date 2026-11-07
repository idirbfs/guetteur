# Plan — Ordonnanceur d'exploitation style VTOM (APP0000)

## 1. Vision

Remplacer le code de test actuel par un **ordonnanceur de production** inspiré de Visual TOM (VTOM) :

- définition de **jobs** et de **chaînes** (DAG avec dépendances succès/échec),
- **calendriers d'exploitation** annuels (jours ouvrés, fériés, exclusions, calendriers exclusifs/composés),
- **date de production** logique (par ex. J‑1) avec **rattrapage** après incident,
- déclenchement par **cron** et par **cycles** (toutes les N minutes/heures, fenêtres de temps),
- exécution mixte : **Jobs Kubernetes**, **commandes shell**, **appels HTTP**,
- **interface web** de pilotage : planning, calendriers visuels, suivi des productions.

## 2. Stack technique

| Domaine | Choix | Justification |
|---|---|---|
| Runtime | Java 21 / Spring Boot 3.4 (existant) | déjà en place, CI/CD prête |
| Persistance | PostgreSQL (StatefulSet K8s) + Spring Data JPA/Flyway | durable, historique conservé |
| Planification | **Moteur maison** : tick toutes les 30 s + `LockProvider` (base) | plus flexible que Quartz pour les calendriers VTOM et la date de production |
| Exécution K8s | Fabric8 Kubernetes Client | lancement de Jobs inline, statuts, logs |
| Exécution externe | `ProcessBuilder` (shell), `RestClient` (HTTP) | modes VTOM locaux et HTTP |
| UI | Thymeleaf + HTMX (+ un peu de JS pour calendriers/planning) | webapp intégrée, sans build frontend séparé, cohérente avec une seule image Docker |
| Sécurité | RabbitMQ non requis ; accès K8s via ServiceAccount RBAC dédié | principe du moindre privilege |

## 3. Modèle de données (cœur métier)

### 3.1 Environnement & applications
- `application` : domaine applicatif (ex. `FINANCE`, `BATCH_ECOM`).
- `environment` : DEV / RECETTE / PROD — tout objet est versionné par environnement.

### 3.2 Jobs
```
job (
  id, application_id, name, description,
  type            -- SHELL | K8S_JOB | HTTP
  task_payload    -- script inline, spec k8s (template), URL+méthode+corps HTTP
  timeout_seconds,
  retry_count, retry_delay_seconds,
  enabled
)
```

### 3.3 Chaînes (DAG) et dépendances
```
chain ( id, application_id, name, ... )
chain_step ( id, chain_id, job_id, name, order_hint )
dependency ( id, chain_step_id, depends_on_step_id,
             condition           -- ON_SUCCESS | ON_FAILURE | ALWAYS
             )
```

### 3.4 Calendriers d'exploitation
```
calendar ( id, application_id, name, kind      -- STANDARD | EXCLUSIVE | COMPOSED
           base_calendar_id                     -- pour EXCLUSIVE/COMPOSED
)
calendar_day ( id, calendar_id, date, status  -- OPEN | CLOSED | EXCLUDED
               label                            -- ex. "Férié", "Inventaire"
)
```
- **STANDARD** : liste de jours ouverts/fermés (initiale = tous les jours ouvrés hors week-ends/fériés).
- **EXCLUSIVE** (comme VTOM) : jours pris d'un calendrier de base **sauf** ceux marqués EXCLUDED d'un autre.
- **COMPOSED** : intersection/union de plusieurs calendriers.

### 3.5 Déclencheurs (planification)
```
trigger ( id, target_type       -- CHAIN | JOB
          target_id,
          calendar_id,                           -- condition de jour
          production_date_offset   -- -1 = J-1 (défaut VTOM), 0 = J
          schedule_type           -- CRON | CYCLIC | MANUAL
          cron_expression,        -- pour CRON
          cycle_seconds, window_start, window_end   -- pour CYCLIC
          catch_up_policy         -- NONE | LATEST | ALL   (rattrapage)
          enabled
)
```

### 3.6 Exécutions (production)
```
production ( id,                              -- la "date de production" d'une chaîne
             chain_id, date_production,       -- date logique (souvent J-1)
             status, started_at, ended_at )

run ( id, production_id, chain_step_id, job_id,
      scheduled_at, started_at, ended_at,
      status            -- WAITING, PENDING, RUNNING, DONE_OK, DONE_KO,
                        -- ABORTED, HELD, SKIPPED
      attempt, exit_code, output_ref, Trigger_detail JSONB )
```

## 4. Comportements clés (règles du moteur)

1. **Éligibilité** : au tick, pour chaque trigger actif — le jour courant est-il "ouvert" selon le calendrier ? Si oui, générer la/les exécutions du jour.
2. **Date de production** : chaque exécution porte une date logique (`J-1` par défaut). Toute l'exploitation parle en date de production, pas en date réelle. Résolution depuis le calendrier : `date_production = dernier jour ouvert avant aujourd'hui` selon sa définition.
3. **Dépendances** : une étape ne passe en `RUNNABLE` que lorsque ses prérequis sont respectés (`ON_SUCCESS` par défaut). Échec → étapes filles en `SKIPPED` sauf condition `ON_FAILURE`/`ALWAYS`.
4. **Enchaînement** : le moteur évalue sous forme de graphe ; les nœuds sont rejouables individuellement (relance) ou chaîne entière (redémarrage à froid).
5. **Rattrapage** : au démarrage du service, détecter les triggers dont les horaires planifiés ont été manqués pendant un arrêt → selon `catch_up_policy` : ignorer, rejouer la dernière, ou rejouer toutes les dates de production manquantes.
6. **Cycles & fenêtres** : le mode `CYCLIC` déclenche toutes les `cycle_seconds` entre `window_start` et `window_end` (type MCS VTOM).
7. **Verrou** : un largage en instance unique (adaptive lock en base) garantit l'unicité, même en cas de redémarrage successif.
8. **Timeouts & retries** : chaque job définit son timeout ; les retries respectent `retry_count/retry_delay`.

## 5. Interface web (par écran, ordre de priorité)

1. **Tableau de bord production** : exécutions du jour (par date de production), statuts live (HTMX polling 5 s), boutons *relancer / maintenir / arrêter*.
2. **Planning J+0..J+14** : par chaîne, croisée avec calendriers — visualiser les prochaines exécutions prévues.
3. **Calendriers** : vue annuelle éditable (clic sur journée → OUVERT / FERMÉ / EXCLU + libellé), gestion des calendriers exclusifs/composés.
4. **Chaînes & jobs** : éditeur de DAG simple (liste ordonnée + conditions de dépendance ; graphique visuel en phase 3), éditeur de payload par type.
5. **Historique** : recherche multi-critères (chaîne, date de production, statut, plage), journal d'exécution, logs.

## 6. Infrastructure K8s

- `postgres` : StatefulSet + PVC + Service + Secret (`app-db`) — manifests dédiés.
- `rbac` : ServiceAccount `app0000-scheduler` habilité à créer/lire
  `jobs.batch` et `pods/logs` dans le namespace (et configurable multi-namespace).
- `deployment.yaml` : variables `SPRING_DATASOURCE_*`, `SCHEDULER_*`, image stable.
- `ingress.yaml` : exposition de la webapp.

## 7. Jalons

### Jalon 1 — Socle & modèle
- [x] Nettoyage du HelloController, ajout JPA/Flyway + PostgreSQL (H2 pour les tests).
- [x] Schéma complet flyway (§3) + entités + repositories.
- [x] CRUD REST des objets (jobs, chaînes, calendriers, triggers) — testable au curl.
- [x] Déploiement Postgres sur le cluster + wiring (manifests `k8s/postgres.yaml`, câblage `deployment.yaml`).

### Jalon 2 — Moteur d'ordonnancement (le cœur)
- [x] Tick 30 s : évaluation calendriers → génération de productions/exécutions.
- [x] Machine à états des `run` : WAITING → PENDING → RUNNING → DONE_OK / DONE_KO…
- [x] Résolution des dépendances DAG (ON_SUCCESS / ON_FAILURE / ALWAYS).
- [x] Exécution `K8S_JOB` (fabric8) + récupération statut/log.
- [x] Exécution `SHELL` + `HTTP`.
- [x] Timeouts, retries, verrou de tick.
- [x] Date de production + rattrapage (`catch_up_policy`).
- [x] Lancement manuel : `POST /api/triggers/{id}/fire`.
- [ ] RBAC appliqué sur le cluster (manifests prêts : `k8s/rbac.yaml`).

### Jalon 3 — Web UI
- [x] Tableau de bord production (live : productions par date, statuts, runs, auto-refresh 5 s).
- [x] Écran calendriers (édition annuelle cliquable, sauvegarde par année).
- [x] Éditeur jobs / chaînes (étapes + dépendances) / triggers (+ fire manuel).
- [ ] Planning J+14 (croisement pipeline × calendriers) — restant.
- [ ] Historique avec recherche multi-critères — restant.

> Front : repo `nodejs/APP0000-UI` (Angular 21, build kaniko → nginx + proxy /api),
> host `app0000-ui.homelab.local`. Le déploiement passe par le même pattern ArgoCD.

### Jalon 4 — Confort d'exploitation
- [x] Maintien / relance / arrêt d'urgence d'un run / d'une production (kill réel shell / job k8s) + API + UI.
- [x] Notifications webhook sur échec (`scheduler.notifications.webhook-url`).
- [x] Audit log des actions opérateur (table, endpoints, écran).
- [x] Heartbeat Prometheus (âge du dernier tick, compteurs runs).
- [ ] RBAC k8s appliqué au cluster (manifests prêts : `k8s/rbac.yaml`).
- [ ] Notifications mail (au-delà du webhook).
- [ ] Grafana Alertmanager branché sur les métriques.

## 8. Risques & points de décision

- **Exécution shell** : se limiter à des commandes dans le conteneur de l'ordonnanceur (images "batch" disposant de clients DB, ssh…) ; les besoins "à distance" passent par `K8S_JOB` ou `HTTP`.
- **Complexité de la vue DAG visuelle** : prévue pour Jalon 3+, liste ordonnée suffisante pour démarrer.
- **Fuseau horaire / DST** : tout stocké en UTC en base, conversion pour les calendriers en `Europe/Paris` configurable.
- **Base de données** : Postgres simple (StatefulSet) d'abord ; si besoin de haute dispo plus tard, passer à l'opérateur CloudNativePG.
