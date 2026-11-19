# Plan : suppression de l'ancien regroupement (S1 back, S2 front)

Spec : `docs/superpowers/specs/2026-11-19-suppression-regroupement-design.md`. Branche back `feat/hierarchie-sans-groupe` (worktree `/home/idir/git/APP0000-wt-sans-groupe`), front `feat/hierarchie-sans-groupe` (worktree `/home/idir/git/APP0000-UI-wt-sans-groupe`).

Principe : une migration Flyway par tranche (V39 à V44, `V38` est déjà pris par `V38__IndexRunsPageRuns.java`), chaque tranche laisse **tous les tests verts** (`mvn -o test`). Migrations de données complexes en **Java** (`src/main/java/db/migration`, comme `V24`/`V38`) pour rester portables H2/PostgreSQL ; chaque migration de données a un test qui la rejoue sur H2 **et** PostgreSQL embarqué (modèle : `MigrationHierarchieTest`, `MigrationHierarchiePostgresTest`, `MigrationHierarchieSupport`). Pas de Mockito. Tout en français.

## Back

### A. Droits (V39)
- Migration : conversion des droits d'ancien regroupement (spec §4, points 1 à 3), insertion des lignes `droit` `APP:<id>` / `ENV:<code>` manquantes (avec `chain_id` / `environment_id`), report des liens `profil_droit`, suppression des droits d'ancien regroupement, `securite_version` + 1, audit `MIGRATION_SANS_REGROUPEMENT` (profils élargis à un environnement).
- Code : `CodeDroit` sans portée ancienne (`parse` refuse, `ancienne()` supprimée), `AppAuth`/`Acces` sans règle (c) ni méthodes sur `Application`, `CatalogueDroits` ne crée plus de droits d'ancien regroupement (MEP rétroattribué par `APP:`/`ENV:`), `DroitsEffectifs`, `AdministrationService` (catalogue sans genre `ANCIEN`), `applicationsVisibles` sur `APP:`/`ENV:`. La colonne `droit.application_id` reste (supprimée en F) mais n'est plus écrite.

### B. Audit et temps réel (V40)
- `audit_log.environment_code`, `audit_log.chain_id` remplis (spec §5), `application_code` supprimée ; `AuditService`, `AuditController` (filtre). `realtime_event.application_code` supprimée, `RelaisOutbox`, `PublicateurTempsReel`, filtre ACL du canal par environnement/chaîne.

### C. Variables (V41)
- Copie des variables `APPLICATION` manquantes en `CHAIN` (comme V21), suppression des lignes `APPLICATION`, retrait de la valeur de l'enum `VariableScope.APPLICATION`, `VariableService` (plus de repli application), `VariableController` (portée refusée 400), recherche.

### D. Connexions et calendriers (V42)
- Doublons de noms par environnement renommés, réécriture du champ `connexion` des `taskPayload` des jobs concernés (spec §3), `connexion.prefixe_secret_herite`, `environment_id NOT NULL`, unicité `(environment_id, name)`, suppression de `application_id`.
- Code : entités, repositories (`findByEnvironmentIdAndName`…), résolution des connexions par l'environnement de la chaîne du job (`ConnexionService`, exécuteurs SQL/SSH/SFTP/FILE_WATCH/EMAIL/MESSAGE, `VerificationExterne`, `AccesSsh`), règle de préfixe (code d'environnement ou préfixe hérité), `ConnexionController`/`CalendarController` (`environmentId` obligatoire, plus d'`applicationId`), droits via `ENV:`.

### E. Jobs (V43)
- Rattachement des jobs à `chain_id` nul (comme V21 : plus petite chaîne qui l'utilise, copies pour les autres), suppression des jobs sans étape ni run (audit), `job.chain_id NOT NULL`, suppression de `job.application_id`.
- Code : `Job` sans `application`, `JobRepository` (par chaîne / environnement), `JobController` (création avec `chainId` obligatoire, droits via la chaîne, `GET /jobs?chainId=&environmentId=`), éditeur de conception (`ChainDesignApplier`, validateur, reconstructeur, sous-chaînes, portabilité).

### F. Chaînes et fin du regroupement (V44)
- Suppression de `chain.application_id`, `chain.groupe`, `droit.application_id`, table `application`.
- Code : `Chain`, `ChainController` (création/modification par `environmentId`, unicité par environnement), `EnvironmentController` (plus de regroupement créé à la demande), suppression de `Application`, `ApplicationRepository`, `ApplicationController`, `EnvironnementAncien` (garder le défaut `_OLD_` de `ChainRepository.save` s'il sert encore aux tests), `RechercheService` (plus de `groupe`), planning/propositions/brouillons/compteurs (`environmentCode` au lieu de `applicationCode`), `PortabiliteService` et `schedctl`, `MetriquesSla` et étiquettes de métriques (`application` = nom/id de chaîne ou code d'environnement, à documenter).

### G. Documentation
- `CLAUDE.md` (modèle, droits, connexions, recherche, hiérarchie), `docs/RUNBOOK-APP0000.md` (sauvegarde, ordre de déploiement), `scripts/renommer-chain-en-application.py` et `docs/RENOMMAGE-APPLICATION.md` (plus d'étape « Groupe »).

## Front (S2)
- Retrait de `/applications` hérité, `Application`, `groupe`, `applicationId` ; listes par environnement ; formulaires connexion/calendrier/chaîne par environnement ; création de job dans l'application ; matrice des droits sans genre `ANCIEN` ; vues `environmentCode`. Tests Vitest et build verts.
