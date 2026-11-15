# Sécurité, profils et droits par application — plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** activer la sécurité OIDC (Keycloak, realm `infra`) avec des profils personnalisables gérés dans APP0000, droits = action × type d'objet × application, cumulatifs.

**Architecture :** les droits vivent en base d'APP0000 (catalogue, profils, attributions) et le back les évalue à chaque requête (cache local invalidé par un compteur de version en base). Keycloak ne fournit que l'identité et l'appartenance au groupe `ordonnanceur`. Le front se connecte en code + PKCE et lit ses droits via `GET /api/me`.

**Tech Stack :** Java 21 / Spring Boot 3.4 / Spring Security resource server / Flyway (H2 `MODE=PostgreSQL` + PostgreSQL) ; Angular 21, Vitest, `angular-oauth2-oidc@21.0.3` (version exacte) ; Keycloak 26.6.

**Spec :** `docs/superpowers/specs/2026-11-15-securite-profils-design.md` (à lire en entier avant toute tâche ; §5 et §7 font foi).

## Global Constraints

- Tout en français : code, commentaires, messages d'erreur, textes d'interface, messages de commit.
- Nouvelle migration **`V14__securite_profils.sql`** uniquement ; aucune ancienne migration modifiée ; SQL compatible H2 `MODE=PostgreSQL` et PostgreSQL.
- Tout nouveau contrôleur : double mapping `/api/v1/...` et `/api/...`.
- **Sécurité désactivée (`scheduler.security.enabled=false`) = comportement actuel inchangé** : tout est permis, aucun écran de connexion. Chaque PR doit pouvoir partir en prod sans rien changer tant que le drapeau est à `false`.
- Pas de Mockito (JDK 27) ; jetons de test via `SecurityMockMvcRequestPostProcessors.jwt()` comme `AclSecurityTest`.
- Jamais de valeur de secret, de `taskPayload` ni d'URL de webhook dans l'audit. Identifiants Keycloak jamais écrits dans un fichier ou un commit.
- Codes de droits : `<CODE_APPLICATION>:<TYPE>:<ACTION>` et `GLOBAL:<TYPE>:<ACTION>`. Types par application : `CHAINE, JOB, VARIABLE, CONNEXION, CALENDRIER, DECLENCHEUR, ALERTE, PLANNING, PRODUCTION, AUDIT` ; globaux : `AGENT, ENVIRONNEMENT, APPLICATION, ADMINISTRATION` ; actions : `READ, WRITE, EXECUTE` (EXECUTE seulement pour `PRODUCTION` ; `PLANNING` et `AUDIT` seulement READ).
- Profils système : `ADMIN` (`inclusion_auto = TOUT`) et `LECTURE_GLOBALE` (`inclusion_auto = LECTURE`), non supprimables, droits non modifiables.
- Claim de groupe : `groups`, groupe requis `ordonnanceur` ; client OIDC `app0000-ui` (validation `azp`) ; issuer `https://keycloak.homelab.local/auth/realms/infra`.
- Commits : messages en français, terminés par `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Fin de branche = PR Gitea, jamais de merge local ni de push sur `main`.
- Environnement : JDK `~/.jdks/openjdk-27.0.1.0.3`, Maven `/home/idir/git/APP0000-wt-e0/.superpowers/tools/apache-maven-3.9.11/bin/mvn` (hors ligne `-o` possible), Node `~/.nvm/versions/node/v20.20.2/bin`.

## Review Focus

1. **Utilisateur qui perd un droit pendant qu'il a l'écran ouvert** : la requête suivante doit être refusée (403) sans reconnexion, et son WebSocket temps réel fermé — test dans la tâche 3 (version) et la tâche 7 (temps réel).
2. **Création d'une application par l'API** : ses droits apparaissent tout de suite dans ADMIN et (en READ) dans LECTURE_GLOBALE, sans redémarrage — test dans la tâche 2.
3. **Listes filtrées** (chaînes, jobs, productions, planning, audit, déclencheurs, connexions, calendriers) : un utilisateur READ sur A seulement ne voit jamais un objet de B, y compris par `GET /{id}` direct (403) et par `GET /productions/{id}/runs` — matrice dans la tâche 4.
4. **Publication de conception par un utilisateur `CHAINE:WRITE` sans `DECLENCHEUR:WRITE`** envoyant une section `triggers` : 403 qui nomme le droit manquant, rien n'est écrit — test dans la tâche 5.
5. **Dernier ADMIN** : retirer ADMIN au dernier détenteur (hors admins initiaux, qui ne peuvent pas le perdre) est refusé (409) — test dans la tâche 6.

---

## Fichiers (back, `src/main/java/com/homelab/app/`)

- `securite/` (nouveau paquet) : `TypeDroit.java`, `ActionDroit.java`, `CodeDroit.java` (record), `Droit.java`, `Profil.java`, `Utilisateur.java`, `InclusionAuto.java` (entités/enums) ; `DroitRepository`, `ProfilRepository`, `UtilisateurRepository`, `VersionSecuriteRepository` ; `CatalogueDroits.java` ; `DroitsEffectifs.java` ; `SynchroUtilisateurFiltre.java` ; `ValidateurAzp.java`.
- `web/AppAuth.java` (réécrit), `web/SecuriteController.java` (`/config/securite`, `/me`), `web/AdministrationController.java`, `web/AdministrationService.java`.
- `config/SecurityConfig.java`, `scheduler/SchedulerProperties.java` (classe `Security`), `scheduler/AuditService.java` (+ résolution d'application), `tempsreel/*` (droits par type, fermeture des sessions).
- Migration `src/main/resources/db/migration/V14__securite_profils.sql`.

## Fichiers (front, `src/app/`, worktree `/home/idir/git/APP0000-UI-wt-securite`)

- `securite/` (nouveau) : `config-securite.ts`, `authentification.ts`, `droits.ts`, `si-droit.directive.ts`, `aucun-droit.ts`.
- `pages/administration/` : `administration.ts`, `profils.ts`, `matrice-droits.ts`, `utilisateurs.ts`.
- Modifiés : `app.config.ts`, `http.interceptor.ts`, `app.routes.ts`, `menu/rubriques.ts`, `temps-reel.ts`, `app.ts`/`app.html` (en-tête), pages à boutons d'action.

---

## PR 1 — back (`/home/idir/git/APP0000-wt-securite`, branche `feat/securite-profils`)

### Task 1 : schéma, entités et catalogue des types

**Files :**
- Create : `src/main/resources/db/migration/V14__securite_profils.sql`, `securite/TypeDroit.java`, `ActionDroit.java`, `InclusionAuto.java`, `CodeDroit.java`, `Droit.java`, `Profil.java`, `Utilisateur.java`, les 4 repositories
- Test : `src/test/java/com/homelab/app/SecuriteSchemaTest.java`, `SecuriteSchemaPostgresTest.java` (étend `AbstractPostgresTest`)

**Interfaces :**
- Produces :
  - `enum TypeDroit { CHAINE, JOB, VARIABLE, CONNEXION, CALENDRIER, DECLENCHEUR, ALERTE, PLANNING, PRODUCTION, AUDIT, AGENT, ENVIRONNEMENT, APPLICATION, ADMINISTRATION; boolean global(); Set<ActionDroit> actions(); }`
  - `enum ActionDroit { READ, WRITE, EXECUTE }`, `enum InclusionAuto { AUCUNE, TOUT, LECTURE }`
  - `record CodeDroit(String application /* null = GLOBAL */, TypeDroit type, ActionDroit action) { String code(); static CodeDroit parse(String); String libelle(); }` — `libelle()` ex. « Lecture des connexions de CHARGE-REPRISE », « Écriture des agents ».
  - Entités `Droit(id, application, type, action)`, `Profil(id, code, libelle, description, systeme, inclusionAuto, Set<Droit> droits)`, `Utilisateur(id, sujet, identifiant, nom, email, premiereConnexion, derniereConnexion, Set<Profil> profils)`.
  - `VersionSecuriteRepository { long lire(); void incrementer(); }` sur une table à une ligne `securite_version(id=1, version)`.
  - Tables : `utilisateur`, `profil`, `droit` (colonne `portee VARCHAR(64) NOT NULL` = code d'application ou `GLOBAL`, + `application_id` nullable `ON DELETE CASCADE`, unique (`portee`, `type`, `action`)), `profil_droit`, `utilisateur_profil`, `securite_version` ; colonne `application_code VARCHAR(64)` nullable sur `audit_log` ; `DROP TABLE application_acl` ; insertion des profils `ADMIN` et `LECTURE_GLOBALE` (`systeme = true`).

- [ ] **Step 1 : tests en échec** — `SecuriteSchemaTest.profilsSystemePresents()` : `profilRepository.findByCode("ADMIN")` présent, `systeme`, `inclusionAuto == TOUT` ; idem `LECTURE_GLOBALE`/`LECTURE`. `codeDroitAllerRetour()` : `CodeDroit.parse("CHARGE-REPRISE:CONNEXION:READ").code()` égal à l'entrée, `parse("GLOBAL:AGENT:WRITE").application() == null`. `typesEtActions()` : `PLANNING.actions() == {READ}`, `PRODUCTION.actions() == {READ, EXECUTE}`, `AGENT.global()`. `SecuriteSchemaPostgresTest.migrationPasseSurPostgres()` : contexte démarré + `versionSecurite.lire() == 0`.
- [ ] **Step 2 :** `mvn -o test -Dtest='SecuriteSchema*'` → échec (classes absentes).
- [ ] **Step 3 :** écrire la migration, les enums, le record et les entités.
- [ ] **Step 4 :** `mvn -o test -Dtest='SecuriteSchema*'` → vert ; puis `mvn -o test` complet → vert (vérifie que rien ne lisait `application_acl`).
- [ ] **Step 5 :** commit `feat(securite): schéma des droits, profils et utilisateurs (V14)`.

### Task 2 : catalogue maintenu automatiquement

**Files :** Create `securite/CatalogueDroits.java` ; Modify `web/ApplicationController.java` (create/delete) ; Test `CatalogueDroitsTest.java`

**Interfaces :**
- Consumes : tâche 1.
- Produces : `CatalogueDroits { void reconcilier(); /* @EventListener(ApplicationReadyEvent) */ void applicationCreee(Application); List<Droit> catalogue(); }` — ajoute aussi chaque droit aux profils `inclusion_auto = TOUT` (tous) et `LECTURE` (action READ) ; chaque modification appelle `VersionSecuriteRepository.incrementer()`.

- [ ] **Step 1 : tests en échec** — `reconcilierCreeLesDroitsDesApplicationsExistantes()` : une application `FIN` existante → 18 droits `FIN:*` (CHAINE R/W, JOB R/W, VARIABLE R/W, CONNEXION R/W, CALENDRIER R/W, DECLENCHEUR R/W, ALERTE R/W, PLANNING R, PRODUCTION R/X, AUDIT R) + 8 droits `GLOBAL:*`. `reconcilierEstIdempotent()` : deux appels → même nombre. `creationDApplicationParApiAlimenteAdmin()` (MockMvc `POST /api/applications`) : ADMIN contient `NEW:JOB:WRITE`, LECTURE_GLOBALE contient `NEW:JOB:READ` mais pas `NEW:JOB:WRITE`. `suppressionDApplicationRetireSesDroits()`. `versionIncrementee()` : la version augmente après une création.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter ; `ApplicationController.create` appelle `applicationCreee` dans la même transaction (méthode `@Transactional`).
- [ ] **Step 4 :** `mvn -o test -Dtest=CatalogueDroitsTest` → vert.
- [ ] **Step 5 :** commit `feat(securite): catalogue des droits tenu à jour (applications, ADMIN, LECTURE_GLOBALE)`.

### Task 3 : identité, droits effectifs, configuration et garde-fous

**Files :** Create `securite/DroitsEffectifs.java`, `securite/SynchroUtilisateurFiltre.java`, `securite/ValidateurAzp.java` ; Modify `config/SecurityConfig.java`, `scheduler/SchedulerProperties.java` ; Test `DroitsEffectifsTest.java`, `IdentiteSecuriteTest.java`

**Interfaces :**
- Produces :
  - Propriétés `scheduler.security.groupe-requis` (défaut `ordonnanceur`), `groups-claim` (défaut `groups`), `client-id` (défaut `app0000-ui`), `admins-initiaux` (liste, défaut vide), `console-utilisateurs-url` (défaut vide). Les anciennes `roles-claim`, `apps-claim`, `admin-role`, `operator-role`, `reader-role` sont supprimées.
  - `DroitsEffectifs { Set<CodeDroit> de(String sujet); boolean possede(String sujet, CodeDroit droit); Set<String> applicationsAvec(String sujet, TypeDroit type, ActionDroit action); }` — union des profils, implications `WRITE ⇒ READ` (même type, même application) et `PRODUCTION:EXECUTE ⇒ PRODUCTION:READ` ; cache `ConcurrentHashMap` par sujet, vidé entièrement quand `VersionSecuriteRepository.lire()` (relu à chaque appel) a changé.
  - `SynchroUtilisateurFiltre` (après l'authentification bearer) : 403 JSON `{"error":"Accès à l'ordonnanceur non accordé"}` si le claim `groups` ne contient pas `groupe-requis` ; sinon upsert `utilisateur` par `sub` (identifiant = `preferred_username`), `derniere_connexion` mise à jour si plus vieille que 5 min ; si l'identifiant est dans `admins-initiaux` et n'a pas ADMIN → ajout + `incrementer()`.
  - Démarrage refusé si `enabled=true` et `admins-initiaux` vide (`IllegalStateException` au message explicite, même style que l'issuer manquant).
  - `ValidateurAzp implements OAuth2TokenValidator<Jwt>` : refuse si `azp` ≠ `client-id` ; combiné au validateur d'issuer dans le `JwtDecoder`.

- [ ] **Step 1 : tests en échec** — `DroitsEffectifsTest` : `unionDesProfils()`, `writeImpliqueRead()`, `executeImpliqueLectureProduction()`, `retraitDeDroitEffectifSansReconnexion()` (attribution retirée → `possede` faux à l'appel suivant), `applicationsAvecFiltreParType()`. `IdentiteSecuriteTest` (`enabled=true`, `admins-initiaux=chef`) : `horsGroupe403()`, `premiereConnexionCreeUtilisateur()`, `adminInitialRecoitAdmin()`, `azpEtrangerRefuse()` (test unitaire du validateur), `demarrageRefuseSansAdminInitial()` (`ApplicationContextRunner` ou contexte attendu en échec).
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** `mvn -o test -Dtest='DroitsEffectifsTest,IdentiteSecuriteTest'` → vert.
- [ ] **Step 5 :** commit `feat(securite): droits effectifs, synchronisation des utilisateurs et garde-fous`.

### Task 4 : `AppAuth` par droits et conversion des contrôles (lecture, listes, actions)

**Files :** Modify `web/AppAuth.java` et tous ses appelants (21 fichiers : `web/*Controller.java`, `scheduler/ChainDesignService`, `ChainVersionService`, `SousChaineService`, `tempsreel/*`) ; `web/ChainVersionController.java` (contrôles ajoutés) ; `web/TriggerController.java` (`GET` filtrés), `web/MonitoringController.java` (`GET /productions/{id}/runs` contrôlé) ; `scheduler/AuditService.java` ; Test `DroitsMatriceTest.java` (remplace `AclSecurityTest` ; adapter `ChainVersionAclTest`, `ConnexionTestAclTest`, `SubChainAclTest`)

**Interfaces :**
- Consumes : `DroitsEffectifs` (tâche 3).
- Produces (`AppAuth`) : `void assertDroit(Application app, TypeDroit type, ActionDroit action)` (403 `AccessDeniedException("Droit manquant : <code>")`), `void assertDroitGlobal(TypeDroit type, ActionDroit action)`, `boolean possede(Application app, TypeDroit type, ActionDroit action)`, `Set<String> applicationsLisibles(TypeDroit type)` (`{"*"}` sécurité désactivée), `Set<String> applicationsLisibles(Authentication auth, TypeDroit type)` (temps réel), `String operatorName()` (inchangé). Les anciennes méthodes (`assertRead`, `assertOperate`, `assertOperator`, `assertAdmin`, `canAccessApplication`, `allowedAppsCodes`, `isAdmin`) sont supprimées. Sécurité désactivée : tout permis.
- Correspondance à appliquer : chaînes/étapes/liens/versions → `CHAINE` (restauration de version = WRITE) ; jobs → `JOB` ; variables → `VARIABLE` ; connexions → `CONNEXION` (test = WRITE) ; calendriers → `CALENDRIER` ; déclencheurs → `DECLENCHEUR` (`POST /triggers/{id}/fire` = `PRODUCTION:EXECUTE`) ; règle d'alerte → `ALERTE` ; planning → `PLANNING` ; productions/runs (lecture) → `PRODUCTION:READ`, `OperatorController` → `PRODUCTION:EXECUTE` ; agents → `GLOBAL:AGENT` ; environnements → `GLOBAL:ENVIRONNEMENT` ; création/modification/suppression d'application → `GLOBAL:APPLICATION:WRITE`, liste des applications = applications avec au moins un READ (toutes avec `GLOBAL:APPLICATION:READ`).
- `AuditService.record(...)` renseigne `audit_log.application_code` en résolvant la cible (`chain N`, `job N`, `connexion N`, `calendar N`, `trigger N`, `variable N`, `production N`, `run N`) ; `GET /audit` : entrées dont `application_code` ∈ `applicationsLisibles(AUDIT)`, entrées sans application visibles seulement avec `GLOBAL:ADMINISTRATION:READ`.

- [ ] **Step 1 : tests en échec** — `DroitsMatriceTest`, utilisateur `lecteurA` (profil avec `A:*:READ`) et applications `A`, `B` : `listesNeMontrentQueA()` sur `/api/chains`, `/api/jobs`, `/api/connexions?applicationId=`, `/api/calendars`, `/api/triggers`, `/api/productions`, `/api/planning`, `/api/audit` ; `accesDirectABRefuse()` : `GET /api/chains/{idB}`, `/api/jobs/{idB}`, `/api/productions/{idProdB}/runs`, `/api/chains/{idB}/versions` → 403 ; `lectureSeuleNePeutRienEcrire()` : `POST /api/jobs` sur A → 403 « Droit manquant : A:JOB:WRITE » ; `executeSansWrite()` : profil `A:PRODUCTION:EXECUTE` → `POST /api/productions/{id}/resume` 200, `PUT /api/jobs/{id}` 403 ; `lectureGlobaleVoitToutNeModifieRien()` ; `securiteDesactiveeToutPermis()` (contexte `enabled=false`, test existant `EngineFlowTest` vert suffit à le prouver, plus un appel direct).
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** réécrire `AppAuth`, convertir les appels un par un selon la correspondance, ajouter les contrôles manquants, compléter `AuditService`.
- [ ] **Step 4 :** `mvn -o test` complet → vert.
- [ ] **Step 5 :** commit `feat(securite): contrôles par droit (type d'objet × application) sur toutes les routes`.

### Task 5 : publication de conception et contenu des jobs

**Files :** Modify `scheduler/ChainDesignService.java` (et lecture de conception, `web/ChainDesignController.java`/DTO de lecture), `web/JobController.java` ; Test `ConceptionDroitsTest.java`

**Interfaces :**
- Consumes : `AppAuth.assertDroit` (tâche 4).
- Règles (spec §5.1) : `PUT /chains/{id}/design` exige `CHAINE:WRITE`, plus `JOB:WRITE` si un job est créé ou modifié, `DECLENCHEUR:WRITE` si `triggers` est présent, `VARIABLE:WRITE` pour `variables`, `ALERTE:WRITE` pour `alertRule`, et `CHAINE:READ` sur l'application cible de chaque étape `SUB_CHAIN` ; tous vérifiés **avant** la validation et toute écriture. Sans `JOB:READ`, `taskPayload` est renvoyé `null` dans la lecture de conception et dans `GET /jobs`.

- [ ] **Step 1 : tests en échec** — `sectionTriggersSansDroit403EtRienEcrit()` (version de la chaîne inchangée, message contient `A:DECLENCHEUR:WRITE`) ; `deplacementSeulAvecChaineWrite()` (positions seules → 200) ; `sousChaineVersApplicationIllisible403()` ; `payloadMasqueSansJobRead()`.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** `mvn -o test -Dtest='ConceptionDroitsTest,ChainDesign*'` → vert.
- [ ] **Step 5 :** commit `feat(securite): droits par section dans la publication de conception`.

### Task 6 : API d'administration, `/api/me` et configuration publique

**Files :** Create `web/SecuriteController.java`, `web/AdministrationController.java`, `web/AdministrationService.java` ; Modify `config/SecurityConfig.java` (route publique `/api/config/securite`, `/api/v1/config/securite`) ; Test `AdministrationTest.java`

**Interfaces :**
- Produces (JSON, double mapping) :
  - `GET /api/config/securite` → `{ "enabled": bool, "issuer": string, "clientId": string }` (public).
  - `GET /api/me` → `{ "identifiant", "nom", "profils": [code], "droits": [code], "consoleUtilisateursUrl" }` (sécurité désactivée : identifiant `homelab`, droits = catalogue complet).
  - `GET /api/admin/droits` → `[{ "portee": "FIN" | "GLOBAL", "droits": [{ "code", "type", "action", "libelle" }] }]`.
  - `GET /api/admin/profils`, `POST /api/admin/profils` `{code, libelle, description}`, `GET|PUT|DELETE /api/admin/profils/{id}`, `PUT /api/admin/profils/{id}/droits` `{ "droits": [code] }` (état complet ; implications appliquées à l'enregistrement : WRITE ajoute READ ; refus 409 sur un profil système).
  - `POST /api/admin/profils/{id}/dupliquer` `{code, libelle}`.
  - `GET /api/admin/utilisateurs` → `[{ id, identifiant, nom, email, derniereConnexion, profils: [code], adminInitial: bool }]`, `PUT /api/admin/utilisateurs/{id}/profils` `{ "profils": [code] }`.
  - Lecture : `GLOBAL:ADMINISTRATION:READ` ; écriture : `GLOBAL:ADMINISTRATION:WRITE`. Chaque écriture : `incrementer()` + audit (`PROFIL_*` cible `profil <id>`, `UTILISATEUR_PROFILS` cible `utilisateur <id>`, détails = codes ajoutés/retirés).

- [ ] **Step 1 : tests en échec** — `configPublique()` (sans jeton, 200) ; `meListeLesDroits()` ; `profilPersonnaliseAppliqueSansReconnexion()` (création profil + attribution → la route visée passe de 403 à 200 au même jeton) ; `profilSystemeNonModifiable409()` ; `dernierAdmin409()` ; `adminInitialNonRetirable409()` ; `dupliquerProfil()` ; `auditDesChangements()`.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** `mvn -o test -Dtest=AdministrationTest` → vert.
- [ ] **Step 5 :** commit `feat(securite): API d'administration des profils et des utilisateurs, /api/me`.

### Task 7 : temps réel selon les droits

**Files :** Modify `tempsreel/TempsReelWebSocketHandler.java`, `SessionTempsReel`, `ConcentrateurSessions.java` ; Test `TempsReelDroitsTest.java`

**Interfaces :**
- Consumes : `AppAuth.applicationsLisibles(Authentication, TypeDroit)`, `VersionSecuriteRepository.lire()`.
- La session retient `applicationsProduction` (`PRODUCTION:READ`), `lectureAgents` (`GLOBAL:AGENT:READ`) et la version de sécurité à l'ouverture ; à chaque `battement()`, si la version a changé, la session est fermée avec le code `4401` et la raison « Droits modifiés ».

- [ ] **Step 1 : tests en échec** — `evenementsDAutreApplicationNonRecus()`, `evenementsAgentsSansDroitNonRecus()`, `sessionFermeeQuandDroitsChangent()`.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** `mvn -o test` complet → vert.
- [ ] **Step 5 :** commit `feat(securite): temps réel filtré par droits, sessions fermées au changement de droits` ; mettre à jour `CLAUDE.md` (§ Sécurité : modèle de droits, propriétés) et `docs/RUNBOOK-APP0000.md` ; push et PR Gitea « feat: sécurité, profils et droits par application (back) ».

---

## PR 2 — front (`/home/idir/git/APP0000-UI-wt-securite`, branche `feat/securite-profils` depuis `origin/main`)

### Task 8 : connexion OIDC conditionnelle

**Files :** Create `securite/config-securite.ts`, `securite/authentification.ts` ; Modify `app.config.ts`, `http.interceptor.ts`, `temps-reel.ts`, `app.ts`/`app.html` ; `package.json` (`angular-oauth2-oidc` **21.0.3** exact) ; Test `securite/authentification.spec.ts`, `http.interceptor.spec.ts`

**Interfaces :**
- Produces : `Authentification { readonly active: Signal<boolean>; readonly utilisateur: Signal<string | null>; demarrer(): Promise<void> /* APP_INITIALIZER : lit /api/config/securite ; si enabled : code + PKCE (S256), redirectUri = origin, scope "openid profile email", refresh token, connexion forcée */; jeton(): string | null; deconnecter(): void }`.
- Intercepteur : `Authorization: Bearer <jeton>` sur `/api/*` si actif ; 401 → `initCodeFlow()` ; 403 → `ApiError` « Droit manquant … » (message du back). Temps réel : `urlTempsReel(lieu, auth.jeton())`, reconnexion avec le jeton rafraîchi ; fermeture `4401` → recharger `/api/me` puis reconnecter.
- En-tête : nom de l'utilisateur + bouton « Déconnexion » quand actif.

- [ ] **Step 1 : tests en échec** — `inactifQuandSecuriteCoupee()` (aucune redirection, pas d'en-tête Authorization) ; `ajouteBearerQuandActif()` ; `redirigeVersConnexionSur401()` ; `urlTempsReelPorteLeJeton()`.
- [ ] **Step 2 :** `npx ng test --watch=false` → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** `npx ng test --watch=false` et `npx ng build` → verts.
- [ ] **Step 5 :** commit `feat(securite): connexion OIDC (code + PKCE) quand le back l'active`.

### Task 9 : droits dans l'interface

**Files :** Create `securite/droits.ts`, `securite/si-droit.directive.ts`, `securite/aucun-droit.ts` ; Modify les pages à actions (`chains.ts`, `jobs.ts`, `calendars.ts`, `triggers.ts`, `variables.ts`, `connexions.ts`, `agents.ts`, `production.ts`, `chain-editor.ts` et `design/*` pour le mode Conception, `menu/rubriques.ts`) ; Test `securite/droits.spec.ts`, `si-droit.directive.spec.ts`

**Interfaces :**
- Produces : `Droits { charger(): Observable<void> /* GET /api/me */; possede(application: string | null, type: TypeDroit, action: ActionDroit): boolean; readonly aucun: Signal<boolean>; readonly consoleUtilisateursUrl: Signal<string | null> }` ; directive `*appSiDroit="{ application: code, type: 'JOB', action: 'WRITE' }"` (masque) et attribut `[appDroitDesactive]` (désactive avec infobulle « Droit manquant »).
- Mode Conception : toggle « Conception » désactivé sans `CHAINE:WRITE` ; bouton « Publier » désactivé si une section modifiée exige un droit absent. Rubriques du menu masquées sans aucun READ du type. Écran « Aucun droit : demandez un profil à un administrateur » quand `aucun()`.

- [ ] **Step 1 : tests en échec** — `writeImpliqueRead()` (même règle que le back), `boutonMasqueSansDroit()`, `rubriqueMasquee()`, `ecranAucunDroit()`, `toutPermisQuandSecuriteCoupee()`.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** tests + build → verts.
- [ ] **Step 5 :** commit `feat(securite): boutons et menus selon les droits`.

### Task 10 : page Administration

**Files :** Create `pages/administration/administration.ts`, `profils.ts`, `matrice-droits.ts`, `utilisateurs.ts` ; Modify `app.routes.ts` (`/administration`, onglets `profils` et `utilisateurs`), `menu/rubriques.ts`, `api.ts`, `models.ts` ; Test un `.spec.ts` par fichier

**Interfaces :**
- Consumes : API de la tâche 6, `Droits`.
- Profils : liste (code, libellé, nb de droits, pastille « système ») ; créer, dupliquer, renommer, supprimer (confirmation en ligne, pas `confirm()`) ; matrice : lignes = « Global » + applications (recherche), colonnes = types × actions, cases à cocher ; cocher WRITE coche READ ; raccourcis par ligne « Tout » et « Lecture seule » ; enregistrement = `PUT …/droits` état complet ; profils système en lecture seule.
- Utilisateurs : tableau (identifiant, nom, dernière connexion, profils en pastilles, verrou pour admin initial) ; édition des profils par cases ; bouton « Gérer les comptes dans Keycloak » (`consoleUtilisateursUrl`, nouvel onglet, `rel="noopener"`).
- Erreurs 409 (dernier ADMIN, profil système) affichées en clair.

- [ ] **Step 1 : tests en échec** — `matriceCocheReadAvecWrite()`, `raccourciLectureSeule()`, `enregistreEtatComplet()`, `profilSystemeLectureSeule()`, `dernierAdminAfficheErreur()`, `lienKeycloak()`.
- [ ] **Step 2 :** lancer → échec.
- [ ] **Step 3 :** implémenter.
- [ ] **Step 4 :** tests + build → verts.
- [ ] **Step 5 :** commit `feat(securite): page Administration (profils, utilisateurs)` ; mettre à jour `CLAUDE.md` du front ; push et PR Gitea « feat: connexion Keycloak, droits et administration (front) ».

---

## PR 3 — Keycloak, infra et activation (back)

### Task 11 : Keycloak, HTTPS de l'interface, confiance CA, essai de bout en bout

**Files :** Create `scripts/keycloak-ordonnanceur.sh` (back) ; Modify `k8s/ingress.yaml` du front (TLS `app0000-ui.homelab.local`, secret mkcert), `k8s/deployment.yaml` du back (CA mkcert montée + `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=…` ou équivalent, sans activer la sécurité)

**Interfaces :**
- Script idempotent (bash + curl + python3), identifiants par `KC_ADMIN_USER`/`KC_ADMIN_PASSWORD`, CA par `KC_CA`, IP par `KC_RESOLVE` : client public `app0000-ui` (standard flow, PKCE `S256`, redirections `https://app0000-ui.homelab.local/*` et `http://localhost:4200/*`, origines web correspondantes), groupe `ordonnanceur` (+ membre `mbelfares`), mapper « Group Membership » `groups` (sans chemin complet) **sur le scope dédié du client uniquement** ; affiche l'URL `…/admin/master/console/#/infra/groups/<id>/members` à mettre dans `console-utilisateurs-url`. Ne touche à aucun autre client du realm.

- [ ] **Step 1 :** lancer le script deux fois → deuxième passage sans modification ; vérifier par l'API que les clients `gitea`, `grafana`, `airflow`, `outline` sont inchangés (comparaison avant/après de leurs `protocolMappers` et scopes).
- [ ] **Step 2 :** essai local : back (sécurité activée, issuer `infra`, `admins-initiaux=mbelfares`) + front `ng serve` sur `http://localhost:4200` ; connexion de `mbelfares` → ADMIN ; créer un profil « Lecteur FIN », vérifier dans le navigateur l'effet immédiat (bouton masqué, 403 sur l'API) ; captures d'écran.
- [ ] **Step 3 :** commit `chore(securite): script Keycloak, TLS de l'interface et confiance CA` (back et front séparément) ; PR.

### Task 12 : activation en production

**Files :** Modify `k8s/deployment.yaml` (back) ; `k8s/postgres.yaml`

- [ ] **Step 1 :** `SCHEDULER_SECURITY_ENABLED=true`, `SCHEDULER_SECURITY_ISSUER_URI=https://keycloak.homelab.local/auth/realms/infra`, `SCHEDULER_SECURITY_ADMINS_INITIAUX=mbelfares`, `SCHEDULER_SECURITY_CONSOLE_UTILISATEURS_URL=<URL de la tâche 11>` ; retirer les réglages du test de charge (threads, pool Hikari, `SCHEDULER_SSH_ENABLED`, secret de test) ; sortir `DB_PASSWORD: change-me-prod` du manifeste (Secret créé hors dépôt, documenté dans le runbook) ; `pilote-charge` à 0 réplique.
- [ ] **Step 2 :** `kubectl apply --dry-run=server -f k8s/` → aucun rejet.
- [ ] **Step 3 :** commit `feat(securite): activation de la sécurité Keycloak en production` ; PR. **Ne pas fusionner soi-même** : le demandeur fusionne après avoir fusionné les PR 1, 2 et 3 dans cet ordre.
