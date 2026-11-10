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

**Modèle** : `Application` → `Job` (type `SHELL | K8S_JOB | HTTP | SQL_SCRIPT | SSH | EMAIL`), `Chain` (DAG de `ChainStep` + `ChainDependency` avec condition `ON_SUCCESS | ON_FAILURE | ALWAYS`), `Calendar` (+ `CalendarDay` saisis, `CalendarOpening` matérialisés sur ±365 j), `JobTrigger` (CRON / CYCLIC / MANUAL, fenêtre horaire, `CatchUpPolicy`, offset de date de production). Connexions (`Connexion`, migration V9) : JDBC, SSH ou SMTP par application, **sans valeur de secret** (`secret_ref` lu par `SecretProvider`). Exécution : `Production` (une par chaîne et date de production, unique) → `Run` (une par étape).

**Moteur** (`scheduler/`) :
- `SchedulerTickRunner` appelle `Engine.tick()` toutes les `scheduler.tick-ms` (30 s). Le tick n'a lieu que sur l'instance qui détient le lease `EngineLease` (`LeaseService`, token de fencing `epoch`, 2 répliques possibles), plus un `ReentrantLock` local.
- Un tick = `TriggerScheduler.computeProductions` (génère les productions, calendrier + créneaux + rattrapage) → `RunScheduler.advance` (machine à états des runs : `WAITING → PENDING → RUNNING → DONE_OK/DONE_KO/SKIPPED`, retries, propagation d'échec selon les dépendances) → `reconcileOrphans` (runs SHELL/HTTP orphelins après crash).
- Les transitions d'état passent par `RunStateService` en CAS SQL avec transactions `REQUIRES_NEW`, effectuées *avant* de lancer les threads asynchrones d'exécution (`scheduler.worker-threads`) — ne pas réintroduire de mise à jour d'état dans la transaction englobante.
- Exécuteurs : interface `RunExecutor` (une implémentation par `JobType` dans `run/executors/` : `ShellExecutor` via `/bin/sh -c`, `HttpExecutor`, `K8sJobExecutor` via Fabric8, activé par `scheduler.k8s.enabled`). `RunScheduler` les indexe par `type()`.
- `SqlScriptExecutor` (JDBC, liens `:NOM` liés, jamais de substitution ; `scheduler.sql.enabled`) et `SshExecutor` (MINA SSHD, empreinte d'hôte obligatoire, variables par l'entrée standard de `sh -s` ; `scheduler.ssh.enabled`) lisent leur connexion par nom dans `taskPayload`. Secrets : `SecretProvider` (`scheduler.secrets.provider=env|k8s`), **jamais de secret en base**, nom de secret préfixé par le code de l'application (`ConnexionService.problemeDeReference`, contrôlé à la création et à chaque run), options sans secret ni option de pilote dangereuse, ajoutés au masquage via `ExecutorSupport.ajouterSecrets`. Spec `docs/superpowers/specs/2026-11-09-connexions-sql-ssh-design.md`.
- `MessageExecutor` (`JobType.MESSAGE`, `scheduler.message.enabled`, défaut `false`) publie sur **Apache Kafka** via une connexion `ConnexionType.KAFKA` (pas de migration : `varchar(8)`). Payload `{"connexion","topic","key","value","headers"}`, variables `{{NOM}}` rendues par `renderPayload`. Succès = acquittement `acks=all` + idempotence, sortie du run = topic/partition/offset (jamais le contenu), « au moins une fois ». **Une variable secrète (ou la valeur d'un secret) dans le message le fait refuser** (pas de fuite sur le topic). Options de connexion en **liste blanche stricte** (`securityProtocol` obligatoire, `saslMechanism`, `bootstrapServers`, `caPem`), JAAS construit par `scheduler/message/ConnexionKafka` (jamais fourni par l'utilisateur), TLS validé par défaut. Client injectable (`FabriqueProducteur`, `SondeKafka`) : les tests utilisent `MockProducer`, sans broker. Spec `docs/superpowers/specs/2026-11-09-message-kafka-design.md`.
- `EmailExecutor` (job `EMAIL`, connexion `SMTP`, jakarta mail/Angus ; `scheduler.email.enabled`, `scheduler.email.ca-file` facultatif) : payload `{"connexion","to","cc","bcc","subject","body","html"}`, expéditeur fixé par la connexion (`options.from`), `{{NOM}}` rendus champ par champ (`TemplateRenderer.renderTexte`, jamais le payload entier). **Règles** : aucun caractère de contrôle dans adresses et sujet (`ValidateurDeCourriel`) ; courrier **refusé** (pas masqué) s'il contient la valeur d'un secret (variable secrète, mot de passe de la connexion) ; compte SMTP = `ssl` ou `starttls` obligatoire, certificat et nom d'hôte toujours validés (jamais `ssl.trust`, jamais `mail.debug`) ; sockets suivis (`SocketsSuivis`) pour l'abort et le délai global ; livraison **au moins une fois** (un retry peut doubler un courrier). Spec `docs/superpowers/specs/2026-11-09-email-design.md`.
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
- **Placement libre des boîtes** (spec `docs/superpowers/specs/2026-11-09-placement-libre-design.md`, migration V10) : `chain_step.pos_x`/`pos_y` (NULL = placement automatique côté front, contrainte CHECK bornes ±100 000). Corps de `PUT /chains/{id}/design` : `steps[].x`/`y` (finis, ±100 000, ensemble ; absents = inchangés) ; lecture : `x`/`y` dans `GET /chains/{id}/steps` et `chainStep` des runs (null pour une étape retirée, dont la position reste en base). Une publication qui ne fait que déplacer (`DetecteurDeDeplacements` : sans section, mêmes étapes/jobs/liens, ≥ 1 position changée) n'est pas refusée pendant une production, bumpe `chain.version`, n'écrit **pas** de `chain_version` et s'audite en `MOVE_CHAIN_STEPS` (cible `chain <id>`) ; mixte ou sans changement = publication normale (instantané avec `x`/`y`). Ne pas lire les positions dans le moteur.
- **Règles à respecter quand tu touches ces zones** : (1) ordre de verrous **ligne `chain` d'abord** (`ChainRepository.lockById`), puis étapes/liens/productions/runs/déclencheurs/variables/alerte ; (2) `chain.version` ne change que par `UPDATE` ciblé (`bumpVersion`, `compareAndBump`), et tout écran qui modifie un élément rattaché à une chaîne la bumpe ; (3) jamais de valeur de secret, de `taskPayload` ni d'URL de webhook dans l'audit ; (4) `TriggerScheduler.markFired` reste un `UPDATE` ciblé ; (5) l'audit des éléments d'une chaîne utilise la cible `chain <id>`.

**Sous-chaînes** (`JobType.SUB_CHAIN`, spec `docs/superpowers/specs/2026-11-09-sous-chaine-design.md`, migration V11) : une étape dont le job est SUB_CHAIN lance la production d'une autre chaîne (autre application possible) et attend sa fin ; payload `{"chainId":12,"offsetDays":0}` ou `{"chain":"nom","application":"CODE"}` (champs inconnus refusés).
- `SubChainExecutor` : `dispatch` crée/adopte/reprend la production fille (`SousChaineLanceur`, REQUIRES_NEW, verrou de la chaîne CIBLE d'abord) sans bloquer de fil ; `poll` relit son statut. Lien dans `run.output_ref = subchain:<id>`, créateur dans `production.parent_run_id` : tout est en base. Date fille = date du parent + `offsetDays`. Fille déjà existante : `DONE_OK` adoptée, en cours adoptée, `DONE_KO`/`ABORTED` reprise seulement si créée par cette étape (sinon échec). Abort du parent propagé à la fille créée par l'étape uniquement. `reconcileOrphans` ignore SUB_CHAIN.
- Cycles et profondeur (`scheduler.subchain.max-depth`, 5) : `SousChaineService` (graphe chaîne -> cible), contrôlé par `ChainDesignValidator` (problèmes `job.taskPayload` par `ref`), `JobController`, `ChainController` (étapes) et en dernier filet à l'exécution. Toute écriture du graphe prend le verrou `subchain_lock` APRÈS le verrou de chaîne et AVANT les verrous de jobs. Droit d'opérer sur l'application cible exigé à la conception ; cible inconnue ou interdite : même message.

**Reprise du travail en cours** : lire `docs/superpowers/HANDOFF-editeur-graphique.md` (état exact des branches/PR, ce qu'il reste, décisions en attente, environnement de dev, méthode de travail, prompt de reprise).

**Gelé / à venir** : agents d'exécution à connexion persistante (style VTOM bdaemon), mis de côté dans un `git stash` local (`pom.xml` websocket + `agent_node`, à renommer en `V9__*` car V6, V7 et V8 sont pris). Sécurité/rôles : préalable obligatoire avant d'ouvrir le service à un client (voir §2 de la spec d'exploitation).

## Tests

JUnit 5 + `@SpringBootTest`/MockMvc, profil `src/test/resources/application.properties` : H2 en mémoire, `scheduler.enabled=false` (le tick est déclenché manuellement via `Engine.tick()` dans les tests). `EngineFlowTest` est un bout-en-bout ordonné (`@TestMethodOrder`) avec exécution SHELL réelle.

## CI/CD

Gitea Actions (`.gitea/workflows/`) : build via Kaniko lancé par `kubectl run` dans le namespace `gitea-runner`. `ci.yaml` (push sur les branches ≠ main ; le statut s'affiche aussi sur la PR) construit sans pousser — les tests tournent dans le `mvn package` du Dockerfile ; `deploy.yaml` (push sur main) pousse l'image dans `registry.homelab.local` puis met à jour le manifeste pour ArgoCD (`docs/argocd-app.yaml`, manifestes dans `k8s/`). Les commits `chore: deploy <sha> [skip ci]` sont automatiques.
