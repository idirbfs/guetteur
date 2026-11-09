# Éditeur graphique de conception des chaînes — plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** concevoir une chaîne (étapes, jobs, dépendances, puis déclencheur, variables, alertes) dans un graphe, la publier en une transaction atomique, et tracer chaque publication dans l'audit.

**Architecture :** Back Spring Boot : un service `ChainDesignService` applique en une transaction l'état voulu envoyé par `PUT /chains/{id}/design` (verrou de version par CAS SQL, refus si production en cours, retrait des étapes déjà exécutées, instantané immuable `chain_version`, audit). Front Angular : un éditeur SVG (dagre, style du graphe de production) dont le brouillon vit dans un store pur côté navigateur, publié d'un bloc.

**Tech Stack :** Java 21, Spring Boot 3.4, Flyway, JUnit 5/MockMvc (H2) + `AbstractPostgresTest` ; Angular 21, Vitest (`npx ng test --watch=false`), `@dagrejs/dagre`.

**Spec :** `docs/superpowers/specs/2026-11-09-editeur-graphique-design.md` (numéros « §6.n » ci-dessous = ses choix de conception).

**Dépôts :** BACK = `/home/idir/git/APP0000` (`S/` = `src/main/java/com/homelab/app/`, `T/` = `src/test/java/com/homelab/app/`). FRONT = `nodejs/APP0000-UI` sur Gitea, à cloner dans un dossier propre (accès et outils : voir la mémoire « Accès Gitea / outils » ; JDK 27 sans Mockito, Node 20 pour le front). Une branche par tranche (`feat/editeur-e0`, `feat/editeur-e1`, `feat/editeur-e2`), fin de branche = pousser + PR Gitea, jamais de merge local.

## Global Constraints

- Migration back : `V8__editeur_graphique.sql` (V6, V7 pris ; ne jamais modifier une ancienne) ; SQL compatible H2 `MODE=PostgreSQL` et PostgreSQL ; `value` est réservé sous H2.
- Tout nouveau contrôleur : double mapping `/api/v1/...` + `/api/...` ; nouvelles routes appellent `AppAuth` comme les existantes.
- Transitions d'état des runs inchangées (CAS `REQUIRES_NEW` via `RunStateService`) : ne pas toucher ce mécanisme.
- Code, commentaires, messages d'erreur et textes d'interface en français. TDD : test rouge avant le code.
- Aucune valeur de secret dans l'instantané ni dans l'audit (nom et indicateur seulement).
- Front : pas de bibliothèque d'interface ni de graphes lourde ; couleurs par variables CSS ; teintes de conception SHELL `#7c83f0`, HTTP `#e06fa8`, K8S_JOB `#c99a6b` (jamais les couleurs d'état) ; condition d'un lien = style du trait ; point lilas `#c9b8f0` = modifié non publié.
- Auteur d'audit : en-tête `X-Operator`, repli `"console"` (même règle que `OperatorController.op`).

## Review Focus

- Chaîne dont **toutes** les étapes sont retirées (état vide) : publication acceptée, graphe vide, pas d'exception.
- **Deux publications simultanées** avec la même version : une réussit, l'autre reçoit 409, rien n'est dupliqué.
- Corps avec **`ref` dupliquée** ou lien vers une `ref` inconnue : 400 désignant l'élément fautif, **aucune** modification en base.
- **Nom d'étape réutilisé** après retrait d'une étape qui avait des runs.
- **Variable secrète** : son contenu n'apparaît ni dans `chain_version.snapshot` ni dans `audit_log.details`.

---

## E0 — BACK : publication atomique

### Task 1 : Migration V8, entités et suppression de chaîne

**Files:** Create `src/main/resources/db/migration/V8__editeur_graphique.sql`, `S/domain/ChainVersion.java`, `S/repository/ChainVersionRepository.java`, `T/ChainVersionSchemaTest.java` ; Modify `S/domain/Chain.java`, `S/domain/ChainStep.java`, `S/web/ChainController.java` (méthode `delete`), `T/ChainDeletionTest.java`.

**Interfaces — Produces :** `Chain.getVersion(): Long` (défaut 0), `ChainStep.isRetired(): boolean` / `setRetired(boolean)` (défaut false), `ChainVersion(chainId, numero, snapshot, who, comment, status, createdAt)`, `ChainVersionRepository.findByChainIdOrderByNumeroDesc(Long): List<ChainVersion>` et `deleteByChainId(Long)`.

- [ ] **Step 1 : test rouge** `ChainVersionSchemaTest` : `chaineNeuveAVersionZero`, `etapeNonRetireeParDefaut`, `instantaneSEnregistreEtSeRelit` (assertions sur `numero`, `snapshot`, `status = "PUBLISHED"`), et dans `ChainDeletionTest` (existant) un cas `suppressionDeChaineSupprimeSesVersions`.
- [ ] **Step 2 :** lancer `mvn test -Dtest=ChainVersionSchemaTest` → FAIL.
- [ ] **Step 3 :** migration : `chain.version BIGINT NOT NULL DEFAULT 0` ; `chain_step.retired BOOLEAN NOT NULL DEFAULT FALSE` ; table `chain_version` (`id` identity, `chain_id` FK, `numero BIGINT`, `snapshot TEXT`, `who VARCHAR(64)`, `comment VARCHAR(500)`, `status VARCHAR(16) DEFAULT 'PUBLISHED'`, `created_at TIMESTAMP`, `UNIQUE (chain_id, numero)`). Entités et dépôt ; `ChainController.delete` appelle `deleteByChainId` avant la suppression.
- [ ] **Step 4 :** `mvn test` (dont `PostgresMigrationsTest`) → PASS. **Step 5 :** commit `feat: migration V8 (version de chaîne, étape retirée, instantanés)`.

### Task 2 : Le moteur ignore les étapes retirées

**Files:** Modify `S/repository/ChainStepRepository.java`, `S/scheduler/TriggerScheduler.java` (≈ ligne 228), `S/scheduler/run/RunScheduler.java` (`evaluateDependencies`) ; Test `T/RetiredStepEngineTest.java`.

**Interfaces — Produces :** `ChainStepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(Long): List<ChainStep>`.

- [ ] **Step 1 : test rouge** (chaîne A → B → C construite par dépôts, B marquée `retired`) : `nouvelleProductionNeCopiePasLEtapeRetiree` (runs de la production = A et C seulement) ; `dependanceVersEtapeRetireeNeBloquePas` (après `Engine.tick()` répétés, C n'est pas `WAITING` à jamais : elle est lancée) ; `anciennesProductionsInchangees` (les runs d'une production déjà créée gardent leur étape).
- [ ] **Step 2 :** FAIL. **Step 3 :** `TriggerScheduler` utilise la nouvelle méthode ; `evaluateDependencies` écarte les dépendances dont `dependsOnStep.isRetired()` (sinon `NOT_YET` éternel, constaté dans le code actuel). **Step 4 :** `mvn test -Dtest=RetiredStepEngineTest,EngineFlowTest,DagJoinTest` → PASS. **Step 5 :** commit `feat: le moteur ignore les étapes retirées`.

### Task 3 : Lectures de conception sans étapes retirées

**Files:** Modify `S/repository/ChainDependencyRepository.java`, `S/web/ChainController.java` (`steps`, `dependencies`, `createsCycle`, `addDependency`) ; Test `T/RetiredStepReadsTest.java`.

**Interfaces — Produces :** `ChainDependencyRepository.findActiveByChainId(Long): List<ChainDependency>` (étape et prérequis non retirés) ; `GET /chains/{id}/steps?includeRetired=true` et `GET /chains/{id}/dependencies?includeRetired=true` (défaut `false`).

- [ ] **Step 1 : test rouge** : `listeSansRetireesParDefaut`, `includeRetiredLesInclut`, `cycleIgnoreLesRetirees` (A→B, B retirée : ajouter B'→A n'est pas un cycle), `dependanceVersEtapeRetireeRefusee` (400).
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter (requête JPQL pour `findActiveByChainId`). **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: les lectures de conception excluent les étapes retirées`.

### Task 4 : Identité d'audit partagée, version bumpée, audit des chaînes/étapes/liens

**Files:** Create `S/web/OperatorIdentity.java` ; Modify `S/web/OperatorController.java` (utilise `OperatorIdentity`), `S/web/ChainController.java`, `S/repository/ChainRepository.java` ; Test `T/ChainCrudAuditTest.java`.

**Interfaces — Produces :** `OperatorIdentity.resolve(String header): String` (`"console"` si nul/vide) ; `ChainRepository.bumpVersion(Long id): int` (`UPDATE chain SET version = version + 1 WHERE id = :id`) ; actions d'audit `CREATE_CHAIN`, `UPDATE_CHAIN`, `DELETE_CHAIN`, `CREATE_STEP`, `UPDATE_STEP`, `DELETE_STEP`, `CREATE_DEPENDENCY`, `DELETE_DEPENDENCY` (cible `"chain <id>"`, `details` = résumé lisible). Les endpoints existants acceptent `@RequestHeader(value = "X-Operator", required = false) String who`.

- [ ] **Step 1 : test rouge** : `creerUneEtapeTraceEtIncrementeLaVersion` (audit `CREATE_STEP`, `who = "alice"` via l'en-tête, `chain.version` +1) ; `sansEnTeteLAuteurEstConsole` ; `supprimerUneDependanceIncrementeLaVersion`.
- [ ] **Step 2 :** FAIL. **Step 3 :** extraire `op` de `OperatorController` ; `ChainController` injecte `AuditService`, appelle `bumpVersion` après chaque opération sur étapes/liens. **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: audit et version sur les écrans chaînes, étapes et liens`.

### Task 5 : Audit des jobs, déclencheurs, variables, règles d'alerte

**Files:** Modify `S/web/JobController.java`, `S/web/TriggerController.java`, `S/web/VariableController.java`, `S/web/AlertRuleController.java` ; Test `T/DesignCrudAuditTest.java`.

**Interfaces — Consumes :** `OperatorIdentity.resolve`. **Produces :** actions `CREATE_JOB`/`UPDATE_JOB`/`DELETE_JOB`, `CREATE_TRIGGER`/`UPDATE_TRIGGER`/`DELETE_TRIGGER`, `CREATE_VARIABLE`/`UPDATE_VARIABLE`/`DELETE_VARIABLE`, `UPDATE_ALERT_RULE` ; cibles `"job <id>"`, `"trigger <id>"`, `"variable <id>"`, `"chain <id>"` (règle d'alerte).

- [ ] **Step 1 : test rouge** : `modifierUnJobTraceAncienneEtNouvelleValeur` (ex. `timeoutSeconds 60 → 120` dans `details`) ; `variableSecreteJamaisEnClairDansLAudit` (la valeur saisie est absente de `audit_log.details`) ; `supprimerUnDeclencheurTrace`.
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter dans chaque contrôleur (résumé champ par champ ; secrets : « valeur modifiée » seulement). **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: audit des écrans jobs, déclencheurs, variables et alertes`.

### Task 6 : Publication — contrat, verrou de version, garde des productions en cours

**Files:** Create `S/web/ChainDesignController.java`, `S/web/DesignDto.java`, `S/scheduler/ChainDesignService.java` ; Modify `S/web/JobController.java` (`GET /jobs/{id}/usage`), `S/repository/ChainRepository.java`, `S/repository/ProductionRepository.java`, `S/repository/ChainStepRepository.java`, `S/web/RestExceptionHandler.java` ; Test `T/ChainDesignGuardTest.java`.

**Interfaces — Produces :**
- `DesignDto.DesignRequest(Long version, String comment, List<StepDesign> steps, List<DependencyDesign> dependencies)` ; `StepDesign(String ref, Long id, String name, JobDesign job)` (`id` nul = nouvelle étape ; `ref` unique dans le corps) ; `JobDesign(Long id, JobController.JobRequest fields, Boolean confirmShared, Boolean duplicate)` (id seul = job tel quel ; id + fields = modification ; fields seul = création) ; `DependencyDesign(String fromRef, String toRef, DependencyCondition condition)` (`toRef` dépend de `fromRef`) ; `DesignResult(long version, List<StepRef> steps)` avec `StepRef(String ref, Long id, Long jobId)`.
- `PUT /chains/{id}/design` (double mapping), en-tête `X-Operator` ; `ChainDesignService.publish(Long chainId, DesignRequest req, String who): DesignResult`.
- `ChainRepository.compareAndBump(Long id, Long expected): int` (`UPDATE chain SET version = version + 1 WHERE id = :id AND version = :expected`) ; `ProductionRepository.findByChainIdAndStatusIn(Long, Collection<ProductionStatus>)` ; `ChainStepRepository.findChainIdsUsingJob(Long jobId): List<Long>` (étapes non retirées).
- `GET /jobs/{id}/usage` (double mapping, dans `JobController`) → `{chains: int}` : nombre de chaînes distinctes ayant une étape non retirée sur ce job (via `findChainIdsUsingJob`).
- Exception `DesignValidationException(List<Problem>)`, `Problem(String ref, String field, String message)` → 400 `{error, problems:[…]}` ; refus de version/production → `ConflictException` (409).

- [ ] **Step 1 : test rouge** : `versionPerimeeRefusee409` (message « modifiée ailleurs ») ; `productionEnCoursRefusee409` (production `RUNNING`, le message nomme l'id de la production) ; `jobPartageUtiliseParChaineEnCoursRefuse409` ; `usageDUnJobCompteLesChaines` (job sur 2 chaînes ⇒ `{chains: 2}`) ; `doublePublicationSimultanee` (2 appels avec la même version : un 200, un 409) ; `corpsVideSurChaineVideAccepte` (état vide : 200, version +1).
- [ ] **Step 2 :** FAIL. **Step 3 :** `publish` en `@Transactional` : charge la chaîne, `auth.assertOperate`, garde productions `PENDING`/`RUNNING` (chaîne et chaînes utilisant les jobs modifiés), puis `compareAndBump` (0 ligne ⇒ 409). L'application des changements est le sujet de la tâche 7 (ici : version et gardes seulement, corps appliqué = rien).
- [ ] **Step 4 :** `mvn test -Dtest=ChainDesignGuardTest` → PASS. **Step 5 :** commit `feat: endpoint de publication (version, garde des productions en cours)`.

### Task 7 : Publication — application des étapes, jobs et dépendances

**Files:** Modify `S/scheduler/ChainDesignService.java`, `S/repository/RunRepository.java` ; Test `T/ChainDesignApplyTest.java`.

**Interfaces — Consumes :** tâche 6. **Produces :** `RunRepository.existsByChainStepId(Long): boolean` ; réponse `DesignResult.steps` complète (id et job de chaque `ref`).

- [ ] **Step 1 : test rouge** : `creeEtapesEtLiensAvecRefs` (3 étapes nouvelles, 2 liens `ON_FAILURE`/`ALWAYS`, `DesignResult` renvoie les ids) ; `etapeAbsenteSansHistoriqueEstSupprimee` ; `toutesLesEtapesRetireesDonneUnGrapheVide` (corps sans étape sur une chaîne dont toutes les étapes ont des runs : 200, lecture par défaut vide, aucune exception) ; `etapeAbsenteAvecRunsEstRetiree` (ligne conservée, `retired = true`, ses liens conservés, absente de la lecture par défaut) ; `nomReutiliseApresRetrait` ; `cycleRefuseSansRienModifier` (400, `problems[0].ref` désigne le lien, base inchangée) ; `refDupliqueeRefusee` ; `lienVersRefInconnueRefuse` ; `jobPartageSansConfirmationRefuse400` ; `jobPartageDupliqueCreeUneCopie` (nom « <nom> (copie) », job d'origine intact) ; `jobCreeDansLaPublication`.
- [ ] **Step 2 :** FAIL. **Step 3 :** valider tout (réf, doublons, jobs existants, cycle sur le graphe voulu) **avant** la première écriture ; puis appliquer : jobs, étapes (créer/renommer/changer de job), retrait ou suppression des absentes, liens (diff avec l'existant). Toute exception annule la transaction.
- [ ] **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: publication atomique des étapes, jobs et dépendances`.

### Task 8 : Publication — instantané, audit détaillé

**Files:** Create `S/scheduler/ChainSnapshotService.java` ; Modify `S/scheduler/ChainDesignService.java` ; Test `T/ChainDesignSnapshotAuditTest.java`.

**Interfaces — Produces :** `ChainSnapshotService.snapshot(Long chainId): String` (JSON : `chain{id,name}`, `steps[{id,name,jobId}]`, `jobs[{id,name,type,taskPayload,timeoutSeconds,retryCount,retryDelaySeconds}]`, `dependencies[{stepId,dependsOnStepId,condition}]`, étapes non retirées seulement) ; une ligne `chain_version` par publication (`numero` = nouvelle `chain.version`, `comment`, `who`) ; audit `PUBLISH_CHAIN_DESIGN`, cible `"chain <id>"`, `details` JSON `{versionAvant, versionApres, changes:[…]}` avec des libellés tels que `étape ajoutée : X`, `lien ajouté : A → B (ON_FAILURE)`, `job modifié : J (timeoutSeconds 60 → 120)`, `étape retirée : X`.

- [ ] **Step 1 : test rouge** : `unInstantaneParPublication` (numéro et commentaire ; l'instantané relu décrit l'état publié) ; `lAuditListeLesChangements` (3 changements connus ⇒ 3 libellés attendus) ; `echecNeLaisseNiInstantaneNiAudit` (publication invalide ⇒ aucune ligne `chain_version` ni `audit_log`) ; `variableSecreteAbsenteDeLInstantane` (chaîne ayant une variable secrète) ; test Postgres équivalent dans une sous-classe d'`AbstractPostgresTest`.
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter dans la même transaction que `publish`. **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: instantané de version et audit détaillé des publications`. Puis pousser `feat/editeur-e0` et ouvrir la PR.

---

## E1 — FRONT : l'éditeur

Convention : un fichier de test `*.spec.ts` à côté de chaque fichier ; chaque tâche termine par `npx ng test --watch=false` et `npx ng build` verts.

### Task 9 : Client d'API et modèle du brouillon

**Files:** Create `src/app/design/draft.ts`, `src/app/design/draft.spec.ts`, `src/app/design/job-tone.ts`, `src/app/design/job-tone.spec.ts` ; Modify `src/app/api.ts`, `src/app/models.ts`.

**Interfaces — Produces :** `Api.publishDesign(chainId: number, body: DesignRequest): Observable<DesignResult>` ; types `DesignRequest`, `DesignResult`, `DraftStep { ref: string; id?: number; name: string; job?: DraftJob }`, `DraftEdge { fromRef: string; toRef: string; condition: Condition }` ; `class Draft` (pure) : `static fromPublished(chain, steps, deps): Draft`, `addStep(name): string` (renvoie la `ref`), `removeStep(ref)`, `setJob(ref, job)`, `addEdge(fromRef, toRef, condition): boolean` (faux si cycle), `setCondition(from, to, c)`, `removeEdge(from, to)`, `undo()`, `redo()`, `isDirty(): boolean`, `dirtyRefs(): Set<string>`, `problems(): string[]` (étape sans job, nom vide), `toRequest(version, comment?): DesignRequest` ; `jobTone(type: JobType): 'shell'|'http'|'k8s'`.

- [ ] **Step 1 : tests rouges** `draft.spec.ts` : `addEdgeRefuseUnCycle`, `undoRedoRestaurentLEtat`, `etapeSansJobBloqueLaPublication` (`problems()` non vide), `toRequestPorteLaVersionEtLesRefs`, `removeStepRetireSesLiens`, `nouvelEtatIdentiqueNEstPasSale`. `job-tone.spec.ts` : un cas par type.
- [ ] **Step 2 :** `ng test` → FAIL. **Step 3 :** implémenter (état immuable, historique par instantanés). **Step 4 :** PASS. **Step 5 :** commit `feat(ui): modèle du brouillon de conception et client de publication`.

### Task 10 : Graphe d'édition

**Files:** Create `src/app/design/design-graph.ts` + `.spec.ts` ; Modify `src/app/graph/layout.ts` seulement si `layoutGraph` ne sait pas prendre des nœuds sans `id` numérique (sinon réutiliser tel quel).

**Interfaces — Consumes :** `Draft`, `jobTone`, `layoutGraph`, tailles `NODE_W`/`NODE_H`. **Produces :** composant `design-graph` : inputs `draft: Draft`, `selectedRef: string | null` ; outputs `selectStep(ref)`, `selectEdge({fromRef,toRef})`, `linkRequested({fromRef,toRef})`.

- [ ] **Step 1 : test rouge** : une carte par étape avec nom, job et « TYPE · timeout · tentatives » ; teinte d'après le type ; point lilas sur les étapes sales ; étape sans job rendue en pointillé ; trait plein / pointillé + étiquette « si échec » / points selon la condition ; **état vide** « Aucune étape » sans exception.
- [ ] **Step 2 :** FAIL. **Step 3 :** copier la forme du `production-graph` (cartes `rx=6`, fond teinté `color-mix`, flèches) avec les variables de conception de la section *Global Constraints*. **Step 4 :** PASS. **Step 5 :** commit `feat(ui): graphe d'édition au style du graphe de production`.

### Task 11 : Création et édition des liens

**Files:** Modify `src/app/design/design-graph.ts` + spec ; Create `src/app/design/edge-popover.ts` + spec.

- [ ] **Step 1 : test rouge** : glisser du rond de droite d'une carte vers le rond de gauche d'une autre émet `linkRequested` ; relâcher ailleurs n'émet rien ; un lien qui créerait un cycle affiche « Ce lien créerait un cycle » et n'est pas ajouté ; clic sur un lien ouvre `edge-popover` (choix `ON_SUCCESS`/`ON_FAILURE`/`ALWAYS`, suppression) ; **équivalent clavier** (focus sur une carte, touche `L` puis flèches/Entrée pour choisir la cible).
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter (événements pointeur, hit-test sur les ronds). **Step 4 :** PASS. **Step 5 :** commit `feat(ui): liens glissés, condition et suppression`.

### Task 12 : Tiroir d'étape et de job

**Files:** Create `src/app/design/step-drawer.ts` + spec.

**Interfaces — Consumes :** `Api.jobs`, `Api.jobUsage(jobId: number): Observable<{ chains: number }>` (à ajouter à `api.ts`, appelle `GET /jobs/{id}/usage` de la tâche 6).

- [ ] **Step 1 : test rouge** : renommer l'étape met à jour le brouillon ; choisir un job existant ; **créer** un job (type, commande/URL, timeout, tentatives, délai) ; modifier un job utilisé par N autres chaînes affiche « utilisé par N chaînes » et **exige** un choix *modifier pour toutes* / *dupliquer pour cette étape* avant d'enregistrer ; supprimer l'étape demande confirmation ; `job.enabled` n'est pas affiché.
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter. **Step 4 :** PASS. **Step 5 :** commit `feat(ui): tiroir de propriétés d'étape et de job`.

### Task 13 : Page « Concevoir », publication et reprise du brouillon

**Files:** Create `src/app/pages/chain-editor.ts` + spec ; Modify `src/app/app.routes.ts` (route `chains/:id/edit`), `src/app/pages/chains.ts` (bouton « Concevoir », création d'une chaîne vide puis ouverture de l'éditeur), `src/app/api.ts` (`steps(chainId, includeRetired = false)` et `deps(chainId, includeRetired = false)` ajoutent `?includeRetired=true`), `src/app/pages/production.ts` + `production.spec.ts`.

- [ ] **Step 1 : test rouge** : `production.spec.ts` `grapheDUneProductionInclutLesEtapesRetirees` (le graphe de production charge étapes et liens avec `includeRetired=true`, une étape retirée ayant un run reste affichée) ; barre d'outils (ajout d'étape, annuler/rétablir) ; compteur « N modifications non publiées » ; **Publier** désactivé tant que `problems()` n'est pas vide ou pendant l'appel (anti double clic) ; succès ⇒ le brouillon repart de l'état publié avec la nouvelle version ; **409** ⇒ message « La chaîne a été modifiée ailleurs » et proposition de recharger ; **409 production en cours** ⇒ message nommant la production ; 400 ⇒ l'erreur est affichée sur la carte désignée par `problems[].ref` ; **Abandonner** revient à l'état publié ; le brouillon est sauvegardé dans `localStorage` (clé par chaîne et version) et proposé à la réouverture, **l'absence ou le refus de `localStorage` ne casse pas la page**.
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter. **Step 4 :** PASS, puis vérification manuelle dans le navigateur (création d'une chaîne de 4 étapes, publication, relance du moteur). **Step 5 :** commit `feat(ui): page de conception avec publication atomique`. Pousser `feat/editeur-e1`, PR.

---

## E2 — Déclencheur, variables, alertes, historique

### Task 14 : Back — sections déclencheur, variables, alertes dans la publication

**Files:** Modify `S/web/DesignDto.java`, `S/scheduler/ChainDesignService.java`, `S/scheduler/ChainSnapshotService.java`, `S/web/AuditController.java` ; Test `T/ChainDesignSectionsTest.java`.

**Interfaces — Produces :** `DesignRequest` étendu de `List<TriggerDesign> triggers`, `List<VariableDesign> variables`, `AlertRuleDesign alertRule` (tous facultatifs ; absent = inchangé) ; `TriggerDesign(Long id, TriggerController.TriggerRequest fields)` limité aux déclencheurs dont `targetId` = la chaîne ; `VariableDesign(Long id, String name, String value, Boolean secret)` en portée `CHAIN` seulement (un secret existant sans `value` reste inchangé) ; `AuditController.list` accepte `target` (filtre exact sur la cible, ex. `chain 7`).

- [ ] **Step 1 : test rouge** : `publieUnDeclencheurCron` ; `declencheurAutreChaineRefuse400` ; `variableSecreteConserveeSansValeur` ; `nomDeVariableReserveRefuse400` (`PATH`) ; `regleDAlerteAppliquee` ; `instantaneContientLesSectionsSansSecret` ; `auditFiltreParCible`.
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter dans la même transaction, mêmes gardes ; libellés d'audit pour déclencheur/variable (« valeur modifiée » pour un secret)/alerte. **Step 4 :** `mvn test` → PASS. **Step 5 :** commit `feat: déclencheur, variables et alertes dans la publication`.

### Task 15 : Front — réglages de la chaîne et onglet Historique ; documentation

**Files:** Create `src/app/design/chain-settings.ts`, `src/app/design/history-tab.ts` + specs ; Modify `src/app/design/draft.ts`, `src/app/pages/chain-editor.ts` ; (back) `CLAUDE.md`, spec §2 (statut).

- [ ] **Step 1 : test rouge** : le tiroir « ⚙ Chaîne » édite déclencheurs (cron/cyclique/manuel, calendrier, créneau, rattrapage), variables de la chaîne (un secret enregistré n'est **jamais** réaffiché) et règle d'alerte ; ces sections entrent dans `toRequest` et dans le compteur de modifications ; l'onglet **Historique** liste `GET /audit?target=chain <id>` (auteur, date, libellés des changements) avec la mention « l'auteur est déclaratif tant que la sécurité est désactivée ».
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter. **Step 4 :** PASS + `ng build`. **Step 5 :** commit `feat(ui): réglages de chaîne et historique des publications`.
- [ ] **Step 6 (back) :** mettre à jour `CLAUDE.md` (éditeur, `chain_version`, publication, audit des CRUD) ; commit `docs: CLAUDE.md, éditeur graphique`. Pousser `feat/editeur-e2`, PR.
