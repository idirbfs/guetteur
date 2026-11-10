# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Projet

APP0000 : ordonnanceur de jobs « style VTOM » (backend). Java 21 / Spring Boot 3.4, PostgreSQL + Flyway, package racine `com.homelab.app`. Le frontend Angular vit dans un dépôt séparé (`nodejs/APP0000-UI`, Nginx qui proxifie `/api/*`). Documentation en français (code, commentaires et messages inclus) — rester en français. Détails et diagrammes : `docs/ARCHITECTURE-ET-BILAN.md`, `docs/PLAN-ORDONNANCEUR.md`, `docs/RUNBOOK-APP0000.md`.

## Commandes

```bash
mvn test                                  # tous les tests (H2 en mémoire, pas de Postgres requis)
mvn test -Dtest=EngineFlowTest            # une classe
mvn test -Dtest=EngineFlowTest#nomMethode # une méthode
mvn package                               # jar dans target/ (Dockerfile : mvn package puis java -jar)
mvn spring-boot:run                       # nécessite Postgres (DB_URL/DB_USER/DB_PASSWORD, défaut localhost:5432/scheduler)
```

Pas de linter configuré. Swagger UI via springdoc ; métriques sur `/actuator/prometheus`.

## Architecture

**Couches** : `web/` (contrôleurs REST) → `scheduler/` (services du moteur) → `repository/` (Spring Data JPA) → `domain/` (entités). Le schéma est géré uniquement par Flyway (`src/main/resources/db/migration/V*.sql`, `ddl-auto=none`) : toute évolution de modèle = nouvelle migration `V<n>__*.sql`, jamais de modification des anciennes. Les tests exécutent aussi les migrations sur H2 en `MODE=PostgreSQL` — le SQL doit rester compatible avec les deux.

**Routes** : chaque contrôleur est mappé sur deux préfixes, `/api/v1/...` et `/api/...` (ex. `@RequestMapping({"/api/v1/jobs", "/api/jobs"})`). Conserver ce double mapping pour tout nouveau contrôleur.

**Modèle** : `Application` → `Job` (type `SHELL | K8S_JOB | HTTP | SQL_SCRIPT | SSH`), `Chain` (DAG de `ChainStep` + `ChainDependency` avec condition `ON_SUCCESS | ON_FAILURE | ALWAYS`), `Calendar` (+ `CalendarDay` saisis, `CalendarOpening` matérialisés sur ±365 j), `JobTrigger` (CRON / CYCLIC / MANUAL, fenêtre horaire, `CatchUpPolicy`, offset de date de production). Connexions (`Connexion`, migration V9) : JDBC ou SSH par application, **sans valeur de secret** (`secret_ref` lu par `SecretProvider`). Exécution : `Production` (une par chaîne et date de production, unique) → `Run` (une par étape).

**Moteur** (`scheduler/`) :
- `SchedulerTickRunner` appelle `Engine.tick()` toutes les `scheduler.tick-ms` (30 s). Le tick n'a lieu que sur l'instance qui détient le lease `EngineLease` (`LeaseService`, token de fencing `epoch`, 2 répliques possibles), plus un `ReentrantLock` local.
- Un tick = `TriggerScheduler.computeProductions` (génère les productions, calendrier + créneaux + rattrapage) → `RunScheduler.advance` (machine à états des runs : `WAITING → PENDING → RUNNING → DONE_OK/DONE_KO/SKIPPED`, retries, propagation d'échec selon les dépendances) → `reconcileOrphans` (runs SHELL/HTTP orphelins après crash).
- Les transitions d'état passent par `RunStateService` en CAS SQL avec transactions `REQUIRES_NEW`, effectuées *avant* de lancer les threads asynchrones d'exécution (`scheduler.worker-threads`) — ne pas réintroduire de mise à jour d'état dans la transaction englobante.
- Exécuteurs : interface `RunExecutor` (une implémentation par `JobType` dans `run/executors/` : `ShellExecutor` via `/bin/sh -c`, `HttpExecutor`, `K8sJobExecutor` via Fabric8, activé par `scheduler.k8s.enabled`). `RunScheduler` les indexe par `type()`.
- `SqlScriptExecutor` (JDBC, liens `:NOM` liés, jamais de substitution ; `scheduler.sql.enabled`) et `SshExecutor` (MINA SSHD, empreinte d'hôte obligatoire, variables par l'entrée standard de `sh -s` ; `scheduler.ssh.enabled`) lisent leur connexion par nom dans `taskPayload`. Secrets : `SecretProvider` (`scheduler.secrets.provider=env|k8s`), **jamais de secret en base**, nom de secret préfixé par le code de l'application (`ConnexionService.problemeDeReference`, contrôlé à la création et à chaque run), options sans secret ni option de pilote dangereuse, ajoutés au masquage via `ExecutorSupport.ajouterSecrets`. Spec `docs/superpowers/specs/2026-11-09-connexions-sql-ssh-design.md`.
- Lancement manuel : `Engine.fire(triggerId)` (contourne calendrier et créneaux) emprunte le même chemin.
- Transverses : `AuditService` (table `audit_log`), `NotificationService`, `SchedulerMetrics` (Micrometer), `ClockService` (horloge injectable, `scheduler.timezone=Europe/Paris`).

**Sécurité** : désactivée par défaut (`scheduler.security.enabled=false`, homelab ouvert). Activée → OIDC resource server (claims `roles` / `apps`), ACL par application (`ApplicationAcl`, `web/AppAuth`). Voir `config/SecurityConfig.java`.

**Exploitation** (livré, spec/plan dans `docs/superpowers/`) :
- `OperatorController` / `OperatorService` : reprise d'une production (`POST /productions/{id}/resume` : remet en `WAITING` les runs `DONE_KO`/`ABORTED` et les `SKIPPED` en aval, conserve les `DONE_OK`) et « forcer OK » d'un run (`POST /runs/{id}/force-ok`). Les deux tracent l'audit et relancent l'avancement après commit.
- Variables (`VariableService`, `VariableController`, migration V6) : portée `APPLICATION` ou `CHAIN`, priorité chaîne > application, secrets masqués. SHELL les reçoit en variables d'environnement (jamais de substitution dans `/bin/sh -c`) ; HTTP et K8S_JOB utilisent `{{NOM}}`.
- Alertes et durée prévue (`AlertService`, `ExpectedDurationService`, `AlertRuleController`, migration V7) : règles par chaîne (`ON_FAILURE`, `ON_OVERRUN`) via webhook ; durée prévue = moyenne des 10 dernières exécutions `DONE_OK`, dépassement détecté par le tick.
- `/productions` et `/audit` : sans `page`, tableau JSON (ancien format) ; avec `page`/`size` (max 200), enveloppe `PageResponse`.

**Éditeur de conception des chaînes** (spec `docs/superpowers/specs/2026-11-09-editeur-graphique-design.md`, plan `docs/superpowers/plans/2026-11-09-editeur-graphique.md`) :
- `PUT /chains/{id}/design` (`ChainDesignController` → `ChainDesignService`) : l'état voulu de la chaîne (étapes, jobs, dépendances ; et, en E2, sections facultatives `triggers`, `variables` CHAIN, `alertRule`) est validé en entier avant toute écriture (`ChainDesignValidator`, `ValidateurDesSections`, erreurs 400 `{error, problems:[{ref, field, message}]}`) puis appliqué en **une** transaction (`ChainDesignApplier`, `ApplicateurDesSections`). Section présente = état complet voulu, absente = inchangée. 409 si la version attendue est périmée ou si une production de la chaîne est `PENDING`/`RUNNING`.
- Chaque publication écrit un instantané immuable dans `chain_version` (`ChainSnapshotService` : pas de valeur de secret, pas d'URL de webhook) et une entrée d'audit `PUBLISH_CHAIN_DESIGN` (`ChangementsDePublication`). Aucune route de lecture des versions n'existe encore (approche C à venir).
- Une étape qui a des runs n'est jamais supprimée : elle est **retirée** (`chain_step.retired`), ignorée des nouvelles productions et des lectures de conception.
- **Règles à respecter quand tu touches ces zones** : (1) ordre de verrous **ligne `chain` d'abord** (`ChainRepository.lockById`), puis étapes/liens/productions/runs/déclencheurs/variables/alerte ; (2) `chain.version` ne change que par `UPDATE` ciblé (`bumpVersion`, `compareAndBump`), et tout écran qui modifie un élément rattaché à une chaîne la bumpe ; (3) jamais de valeur de secret, de `taskPayload` ni d'URL de webhook dans l'audit ; (4) `TriggerScheduler.markFired` reste un `UPDATE` ciblé ; (5) l'audit des éléments d'une chaîne utilise la cible `chain <id>`.

**Canal temps réel** (WebSocket brut, package `tempsreel/`, spec `docs/superpowers/specs/2026-11-09-temps-reel-design.md`, runbook pour Nginx) :
- Point d'entrée `/api/v1/ws/events` et `/api/ws/events` (`TempsReelWebSocketHandler`) : trames JSON `HELLO`, indices `RUN_UPDATED` / `PRODUCTION_UPDATED` / `CHAIN_UPDATED` (jamais de donnée métier : le client relit en REST), `PONG` ; le client envoie `subscribe` (`chainIds`) et `ping`. Contrat figé (le front en dépend) : ne pas changer les noms de types ni de champs.
- **Émission** : `PublicateurTempsReel.publier(...)` enregistre l'événement en `afterCommit` (jamais avant le commit, rien si annulé, hors transaction immédiat), n'attend jamais et n'échoue jamais (file mémoire bornée). Elle est automatique sur les points de passage uniques : les CAS `RunRepository.cas`, `ProductionRepository.cas` / `casTerminal` et `ChainRepository.bumpVersion` / `compareAndBump` (aspect `EmissionParAspect`). **Toute nouvelle transition d'état doit passer par ces CAS, ou appeler `PublicateurTempsReel` explicitement** (comme `OperatorService`, `TriggerScheduler`, `ChainController`) ; un nouvel écran qui bumpe la version de chaîne émet `CHAIN_UPDATED` sans rien ajouter. Ne jamais mettre de donnée métier, de secret, d'URL ni de jeton dans un événement ou un journal du canal.
- Deux répliques : fan-out par la table `realtime_event` (migration V12, `RelaisOutbox`, lue seulement par une réplique qui a des clients, purgée après 5 min) ; une réplique ne relit jamais ses propres lignes. Sessions : file d'envoi bornée par client (un client lent est déconnecté, jamais attendu). Sécurité : jeton en `?access_token=` recopié en en-tête puis retiré de la requête par `FiltreJetonWebSocket` (avant Spring Security), ACL par application à chaque livraison (`AppAuth.allowedAppsCodes(Authentication)`), session fermée à l'expiration du jeton. En test, `scheduler.realtime.outbox-enabled=false` par défaut (les contextes Spring partagent la base H2) ; seul `FanOutTempsReelTest` l'active.

**Reprise du travail en cours** : lire `docs/superpowers/HANDOFF-editeur-graphique.md` (état exact des branches/PR, ce qu'il reste, décisions en attente, environnement de dev, méthode de travail, prompt de reprise).

**Gelé / à venir** : agents d'exécution à connexion persistante (style VTOM bdaemon), mis de côté dans un `git stash` local (`pom.xml` websocket + `agent_node`, à renommer en `V9__*` car V6, V7 et V8 sont pris). Sécurité/rôles : préalable obligatoire avant d'ouvrir le service à un client (voir §2 de la spec d'exploitation).

## Tests

JUnit 5 + `@SpringBootTest`/MockMvc, profil `src/test/resources/application.properties` : H2 en mémoire, `scheduler.enabled=false` (le tick est déclenché manuellement via `Engine.tick()` dans les tests). `EngineFlowTest` est un bout-en-bout ordonné (`@TestMethodOrder`) avec exécution SHELL réelle.

## CI/CD

Gitea Actions (`.gitea/workflows/`) : build via Kaniko lancé par `kubectl run` dans le namespace `gitea-runner`. `ci.yaml` (push sur les branches ≠ main ; le statut s'affiche aussi sur la PR) construit sans pousser — les tests tournent dans le `mvn package` du Dockerfile ; `deploy.yaml` (push sur main) pousse l'image dans `registry.homelab.local` puis met à jour le manifeste pour ArgoCD (`docs/argocd-app.yaml`, manifestes dans `k8s/`). Les commits `chore: deploy <sha> [skip ci]` sont automatiques.
