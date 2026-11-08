# Documentation Complète — Ordonnanceur APP0000 (Style VTOM)

Ce document récapitule l'architecture, le modèle de données, le fonctionnement interne du moteur, la sécurité, l'observabilité et la chaîne CI/CD GitOps construits jusqu'à présent.

---

## 1. Architecture Globale

L'ordonnanceur est découpé en deux dépôts Git déployés sur Kubernetes via Gitea Actions (Kaniko) et ArgoCD :
- **`spring-boot/APP0000`** : Backend Java 21 / Spring Boot 3.4 (API REST `/api/v1`, moteur d'ordonnancement, exécuteurs, Flyway, métriques Micrometer).
- **`nodejs/APP0000-UI`** : Frontend Angular 21 servi par Nginx (qui reverse-proxyfie `/api/*` vers le backend avec résolution DNS dynamique `kube-dns`).

```mermaid
flowchart TB
    subgraph Client["Poste Opérateur"]
        Browser["Navigateur Web"]
    end

    subgraph K8s["Cluster Kubernetes"]
        Ingress["Ingress NGINX\n(app0000.homelab.local\napp0000-ui.homelab.local)"]

        subgraph NS_UI["Namespace: app0000-ui"]
            UI["Pod UI (Nginx + Angular 21)\nReverse Proxy /api -> backend"]
        end

        subgraph NS_APP["Namespace: app0000"]
            App["Pod Backend (Spring Boot 3.4)\nServiceAccount: scheduler"]
            PG[("PostgreSQL 16\nStatefulSet + PVC 5Gi")]
            K8sJob["Jobs Kubernetes (batch/v1)\nsched-run-*"]
        end

        subgraph NS_MON["Namespace: monitoring"]
            Prom["Prometheus\n(ServiceMonitor + PrometheusRule)"]
            AM["Alertmanager"]
            Grafana["Grafana\n(Dashboard provisionné)"]
        end
    end

    Browser -->|HTTP| Ingress
    Ingress -->|app0000-ui| UI
    Ingress -->|app0000| App
    UI -->|Proxy /api/v1\nresolver kube-dns| App
    App -->|JPA / Flyway V1..V5\nLease & CAS SQL| PG
    App -->|Fabric8 API\nRBAC scheduler-jobs| K8sJob
    App -->|ProcessBuilder\n/bin/sh -c| App
    App -->|HttpClient| App
    Prom -->|Scrape /actuator/prometheus| App
    Prom -->|Firing Alerts| AM
    Grafana -->|Query| Prom
```

---

## 2. Modèle de Données (Schéma Relationnel V1 → V5)

Le schéma évolue strictement par migrations Flyway (`V1` à `V5`) :

```mermaid
erDiagram
    APPLICATION ||--o{ JOB : "contient"
    APPLICATION ||--o{ CHAIN : "contient"
    APPLICATION ||--o{ CALENDAR : "contient"
    APPLICATION ||--o{ APPLICATION_ACL : "autorise (V4)"

    CALENDAR ||--o{ CALENDAR : "base_calendar_id"
    CALENDAR ||--o{ CALENDAR_DAY : "jours saisis (V1)"
    CALENDAR ||--o{ CALENDAR_OPENING : "matérialisé [N-365..N+365] (V5)"

    CHAIN ||--o{ CHAIN_STEP : "étapes"
    JOB ||--o{ CHAIN_STEP : "exécute"
    CHAIN_STEP ||--o{ CHAIN_DEPENDENCY : "step_id"
    CHAIN_STEP ||--o{ CHAIN_DEPENDENCY : "depends_on_step_id"

    CALENDAR ||--o{ JOB_TRIGGER : "filtre"
    CHAIN ||--o{ JOB_TRIGGER : "target_id (CHAIN)"

    CHAIN ||--o{ PRODUCTION : "instancie"
    PRODUCTION ||--o{ RUN : "contient"
    CHAIN_STEP ||--o{ RUN : "étape"
    JOB ||--o{ RUN : "job"

    APPLICATION {
        bigint id PK
        varchar code UK
        varchar name
    }
    JOB {
        bigint id PK
        bigint application_id FK
        varchar name
        varchar type "SHELL | K8S_JOB | HTTP"
        text task_payload
        int timeout_seconds
        int retry_count
        int retry_delay_seconds
    }
    CHAIN_DEPENDENCY {
        bigint id PK
        bigint chain_step_id FK
        bigint depends_on_step_id FK
        varchar dependency_condition "ON_SUCCESS | ON_FAILURE | ALWAYS"
    }
    CALENDAR_OPENING {
        bigint id PK
        bigint calendar_id FK
        date jour
        varchar jour_etat "OPEN | CLOSED"
        varchar label
    }
    JOB_TRIGGER {
        bigint id PK
        bigint target_id
        bigint calendar_id FK
        int production_date_offset "ex: -1 (J-1)"
        varchar schedule_type "CRON | CYCLIC | MANUAL"
        varchar cron_expression
        int cycle_seconds
        time window_start_time
        time window_end_time
        varchar catch_up_policy "NONE | LATEST | ALL"
        timestamp last_fired_at
    }
    PRODUCTION {
        bigint id PK
        bigint chain_id FK
        date date_production "UQ(chain_id, date_production)"
        varchar status "PENDING | RUNNING | DONE_OK | DONE_KO | ABORTED"
    }
    RUN {
        bigint id PK
        bigint production_id FK
        bigint chain_step_id FK
        bigint job_id FK
        varchar status "WAITING..DONE_OK/KO"
        int attempt
        int exit_code
        timestamp next_attempt_at
        text output_ref
        text details
    }
    SCHEDULER_LEASE {
        varchar lease_name PK
        varchar holder
        bigint epoch "fencing token"
        timestamp expires_at
    }
    AUDIT_LOG {
        bigint id PK
        timestamp ts
        varchar action
        varchar target
        varchar who
        text details
    }
```

---

## 3. Cycle d'un Tick du Moteur

Toutes les 30 secondes (`SchedulerTickRunner`), le moteur exécute la séquence suivante :

```mermaid
sequenceDiagram
    autonumber
    participant Runner as SchedulerTickRunner
    participant Engine as Engine
    participant Lease as LeaseService (DB)
    participant Trig as TriggerScheduler
    participant Cal as CalendarService
    participant RunSched as RunScheduler
    participant Exec as RunExecutor (Shell/HTTP/K8s)
    participant Metrics as SchedulerMetrics

    Runner->>Engine: tick()
    Engine->>Lease: acquireEngineTick(90s)
    alt Lease détenu par une autre instance
        Lease-->>Engine: false (abandon du tick)
    else Lease acquis / renouvelé (epoch++)
        Lease-->>Engine: true
        Engine->>Trig: computeProductions(now)
        loop Pour chaque JobTrigger actif (CRON / CYCLIC)
            Trig->>Trig: Calcule créneaux dans ]last_fired_at, now]
            Trig->>Trig: Applique CatchUpPolicy (NONE / LATEST / ALL)
            loop Pour chaque créneau retenu
                Trig->>Cal: isOpen(calendar, fireDate) (lit calendar_opening)
                alt Jour fermé au calendrier
                    Cal-->>Trig: false (créneau ignoré)
                else Jour ouvert
                    Cal-->>Trig: true
                    Trig->>Cal: resolve(fireDate + offset) -> business_date
                    Trig->>Trig: Crée Production (PENDING) + Runs (WAITING) si absente
                end
            end
            Trig->>Trig: Met à jour last_fired_at = now
        end

        Engine->>RunSched: advance()
        loop Pour chaque Production PENDING ou RUNNING
            loop Pour chaque Run de la production
                RunSched->>RunSched: Évalue DAG / CAS SQL (WAITING -> PENDING / SKIPPED)
                RunSched->>Exec: dispatch(run) si PENDING & next_attempt_at <= now
                RunSched->>Exec: poll(run) si RUNNING (K8S_JOB)
            end
            RunSched->>RunSched: reconcile(production) via CAS SQL
        end

        Engine->>RunSched: reconcileOrphans()
        Note over RunSched: Runs SHELL/HTTP en RUNNING > 15 min<br/>(suite à crash pod) -> DONE_KO (exit 500)
    end
    Runner->>Metrics: tickDone() (met à jour lastTickEpochMs)
```

---

## 4. Machines à États (Transitions CAS SQL)

Toutes les transitions passent par des requêtes atomiques `UPDATE ... WHERE id = :id AND status = :expected` afin d'éviter toute condition de course entre threads d'exécution, ticks moteur et actions opérateur.

### 4.1 Cycle de vie d'un `Run`

```mermaid
stateDiagram-v2
    [*] --> WAITING : Création de la production

    WAITING --> PENDING : Prérequis DAG satisfaits\n(ON_SUCCESS / ON_FAILURE / ALWAYS)
    WAITING --> SKIPPED : Prérequis échoué / sauté\nnon compatible avec la condition
    WAITING --> HELD : Action opérateur (hold)

    HELD --> WAITING : Action opérateur (release)
    PENDING --> HELD : Action opérateur (hold)

    PENDING --> RUNNING : Dispatch exécuteur\n(attempt++, CAS PENDING->RUNNING)

    RUNNING --> DONE_OK : Exit 0 / HTTP 2xx / K8s Complete
    RUNNING --> PENDING : Échec & attempt < 1 + retryCount\n(next_attempt_at = now + delay)
    RUNNING --> DONE_KO : Échec & retries épuisés\nou Orphelin réconcilié (>15 min)

    WAITING --> ABORTED : Action opérateur (abort)
    PENDING --> ABORTED : Action opérateur (abort)
    HELD --> ABORTED : Action opérateur (abort)
    RUNNING --> ABORTED : Action opérateur (abort)\n+ Kill réel (Process / Job K8s)

    DONE_OK --> [*]
    DONE_KO --> [*]
    SKIPPED --> [*]
    ABORTED --> [*]
```

> **Garde-fou opérateur** : un run à l'état `ABORTED` est définitivement verrouillé ; si le thread asynchrone d'un exécuteur se termine juste après, `RunStateService` ignore son retour.

### 4.2 Cycle de vie d'une `Production`

```mermaid
stateDiagram-v2
    [*] --> PENDING : Créneau déclenché (ou fire manuel)
    PENDING --> RUNNING : Au moins un run actif
    RUNNING --> DONE_OK : Tous les runs terminaux (aucun KO/ABORTED)
    RUNNING --> DONE_KO : Tous les runs terminaux (≥ 1 DONE_KO ou ABORTED)\n+ incrémente scheduler_productions_ko_total
    PENDING --> ABORTED : Arrêt opérateur de la chaîne
    RUNNING --> ABORTED : Arrêt opérateur de la chaîne

    DONE_OK --> PENDING : Relance complète opérateur (rerunProduction)
    DONE_KO --> PENDING : Relance complète opérateur (rerunProduction)
    ABORTED --> PENDING : Relance complète opérateur (rerunProduction)
```

---

## 5. Calendriers Matérialisés et Calcul de la Date de Production (`business_date`)

Conformément aux décisions du **Jalon 0** :
1. **Matérialisation (`calendar_opening`)** : Au démarrage et à chaque modification d'un calendrier, toutes les dates de `[J-365, J+365]` sont générées explicitement (`OPEN` ou `CLOSED`), en tenant compte de l'héritage d'un éventuel calendrier de base.
2. **Le cron déclenche, le calendrier filtre** : Si le jour réel du tirage est `CLOSED`, le créneau est ignoré.
3. **Résolution de la `business_date`** : À partir de `date_tirage + production_date_offset` (ex. `J-1`), le moteur recule dans `calendar_opening` jusqu'au premier jour `OPEN`.

```mermaid
flowchart LR
    Fire["Tirage le Lundi 09/11 à 02:00\n(offset = -1)"] --> CheckFire{"Lundi 09/11\nOPEN ?"}
    CheckFire -- Non --> Skip["Créneau ignoré"]
    CheckFire -- Oui --> Offset["Base = 09/11 - 1j\n= Dimanche 08/11"]
    Offset --> CheckDim{"Dim 08/11\nOPEN ?"}
    CheckDim -- "Non (Week-end)" --> Recul1["Recul -> Sam 07/11"]
    Recul1 --> CheckSam{"Sam 07/11\nOPEN ?"}
    CheckSam -- "Non (Week-end)" --> Recul2["Recul -> Ven 06/11"]
    Recul2 --> CheckVen{"Ven 06/11\nOPEN ?"}
    CheckVen -- Oui --> Prod["business_date = 2026-11-06\nCrée Production (chaîne, 2026-11-06)"]
```

---

## 6. Sécurité OIDC & Cloisonnement par Application (Jalon 1)

L'API est versionnée sous `/api/v1` et supporte deux modes via `scheduler.security.enabled` :
- `false` (défaut homelab) : ouvert, identité `homelab`.
- `true` : Resource Server OAuth2 JWT (Keycloak).

```mermaid
flowchart TD
    Req["Requête HTTP /api/v1/..."] --> SecEnabled{"scheduler.security.enabled ?"}
    SecEnabled -- "false (Homelab)" --> Allow["Autorisé (identité = homelab)"]
    SecEnabled -- "true (OIDC)" --> JWT["Validation JWT\n(issuer-uri Keycloak)"]
    JWT --> Extract["Extraction des claims :\n- roles (admin / operator / reader)\n- apps (ex: ['FIN', 'EXPLOIT'] ou '*')"]
    Extract --> IsAdmin{"Rôle admin ?"}
    IsAdmin -- Oui --> Allow
    IsAdmin -- Non --> CheckApp{"Code application dans\nclaim 'apps' ?"}
    CheckApp -- Non --> Deny403["HTTP 403 Forbidden\n(ou filtré des listes)"]
    CheckApp -- Oui --> CheckWrite{"Action d'écriture /\nopération ?"}
    CheckWrite -- Non (GET) --> Allow
    CheckWrite -- Oui (POST/PUT/DELETE) --> HasOp{"Rôle operator ?"}
    HasOp -- Oui --> Allow
    HasOp -- Non --> Deny403
```

---

## 7. Chaîne CI/CD & GitOps (Jalon 0.5)

Les deux dépôts partagent la même mécanique de déploiement continu sans intervention manuelle :

```mermaid
sequenceDiagram
    autonumber
    actor Dev as Développeur
    participant Gitea as Gitea (spring-boot/APP0000\nnodejs/APP0000-UI)
    participant Runner as Gitea Runner\n(concurrency: deploy-production)
    participant Kaniko as Pod Kaniko
    participant Reg as Registry (registry.homelab.local)\n+ Kaniko Cache
    participant Argo as ArgoCD

    Dev->>Gitea: git push origin main
    Gitea->>Runner: Déclenche workflow Deploy (sérié)
    Runner->>Kaniko: Lance pod kaniko-deploy-<sha>
    Kaniko->>Reg: Lit / écrit couches (--cache=true)
    Kaniko->>Reg: Push image :<short_sha>
    Runner->>Gitea: Commit & push k8s/deployment.yaml\n"chore: deploy <sha> [skip ci]"
    Gitea->>Argo: Webhook POST /api/webhook (secret partagé)
    Argo->>Gitea: Refresh immédiat du manifeste k8s/
    Argo->>Argo: RollingUpdate du Deployment dans le cluster
```

---

## 8. Observabilité & Alerting (Jalon 4)

```mermaid
flowchart LR
    subgraph App["Pod Backend APP0000"]
        M1["scheduler_last_tick_seconds_ago (Gauge)"]
        M2["scheduler_runs_dispatched_total (Counter)"]
        M3["scheduler_runs_aborted_total (Counter)"]
        M4["scheduler_productions_ko_total (Counter)"]
    end

    SM["ServiceMonitor\napp0000-scheduler\n(label: release=monitoring)"]
    Prom["Prometheus"]
    Rule["PrometheusRule\n- SchedulerHeartbeatLost (>95s / 3m)\n- SchedulerProductionFailed (increase KO > 0)"]
    AM["Alertmanager"]
    Graf["Grafana Dashboard\nuid: ordonnanceur-app0000"]

    App -->|"/actuator/prometheus (30s)"| SM --> Prom
    Prom --> Rule --> AM
    Prom --> Graf
```

---

## 9. Récapitulatif des Endpoints `/api/v1` et Écrans UI

| Domaine | Endpoints Backend (`/api/v1`) | Écran Angular (`APP0000-UI`) |
|---|---|---|
| **Productions & Suivi** | `GET /productions?date=&chainId=`<br>`GET /productions/{id}/runs` | **Production** (`/dashboard`) : vue par date de prod, auto-refresh 5s, sorties dépliables, boutons d'action |
| **Actions Opérateur** | `POST /runs/{id}/rerun\|hold\|release\|abort`<br>`POST /productions/{id}/rerun\|abort` | Intégré aux lignes de production et de runs sur le dashboard |
| **Planning Prévisionnel** | `GET /planning?days=14` | **Planning** (`/planning`) : matrice Chaînes × Jours (7/14/21j), jours fermés, dates de prod prévisionnelles |
| **Jobs** | `GET/POST/PUT/DELETE /jobs` | **Jobs** (`/jobs`) : création/suppression `SHELL`, `K8S_JOB`, `HTTP`, timeouts, retries |
| **Chaînes (DAG)** | `GET/POST/PUT/DELETE /chains`<br>`.../steps`, `.../dependencies` | **Chaînes** (`/chains`) : éditeur d'étapes et de liens (`ON_SUCCESS`, `ON_FAILURE`, `ALWAYS`) |
| **Calendriers** | `GET/POST/PUT/DELETE /calendars`<br>`GET/PUT /calendars/{id}/days?year=` | **Calendriers** (`/calendars`) : grille annuelle 12 mois cliquable, sauvegarde par année + matérialisation |
| **Déclencheurs** | `GET/POST/PUT/DELETE /triggers`<br>`POST /triggers/{id}/fire` | **Déclencheurs** (`/triggers`) : `CRON`, `CYCLIC`, `MANUAL`, offset J-N, rattrapage, bouton **▶ fire** |
| **Historique & Audit** | `GET /audit?limit=` | **Historique** (`/history`) : recherche multi-critères + journal d'audit des actions opérateur |
| **OpenAPI** | `/v3/api-docs`, `/swagger-ui.html` | — |

---

## 10. État des Jalons et Prochaines Étapes

| Jalon | Statut | Contenu livré |
|---|---|---|
| **Jalon 0 — Cadrage** | ✅ Acté | `docs/CADRAGE-JALON0.md` : statuts, transitions, `business_date`, DST, modèle d'erreur, SLO, invariants |
| **Jalon 0.5 — Pipeline** | ✅ Livré | Webhooks Gitea→ArgoCD, cache Kaniko, `concurrency` sur les workflows, manifests ArgoCD versionnés |
| **Jalon 1 — Socle & Sécurité** | ✅ Livré | `/api/v1`, OpenAPI, OIDC JWT + rôles (`admin`/`operator`/`reader`) + ACL par application, `AclSecurityTest` |
| **Jalon 2 — Moteur Fiable** | ✅ Livré | Transitions CAS SQL, lease multi-instance (`scheduler_lease` + `epoch`), `Clock` injecté, réconciliation des orphelins, calendriers matérialisés (`calendar_opening` V5), 15 tests verts |
| **Jalon 3 — Orchestration Riche** | ⏳ À venir | Paramètres/variables inter-jobs, verrous et quotas de ressources (mutex avec TTL), files de priorité, déclencheurs webhook, liste blanche SSRF sur `HTTP` |
| **Jalon 4 — Exploitation Avancée** | 🟡 En grande partie livré | Livré : rerun/hold/release/abort, kill réel, audit, métriques, alertes Prometheus, dashboard Grafana, planning J+14, runbook.<br>Reste : forçage en succès, saut d'étape, SLA (retard/durée anormale), simulation « et si férié » |
| **Jalon 5 — Haute Dispo & Données** | ⏳ À venir | CloudNativePG, passage à 2 répliques du backend (le lease est déjà prêt), purge/rétention des runs |
| **Jalon 6 — Cycle de Vie & GitOps** | ⏳ À venir | Versioning immuable des définitions de jobs, import/export YAML, promotion inter-environnements, CLI `schedctl` |
