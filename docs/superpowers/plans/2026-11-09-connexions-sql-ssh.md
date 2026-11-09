# Connexions, SQL_SCRIPT et SSH — plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** exécuter de vrais jobs SQL (JDBC) et SSH à partir d'une entité Connexion qui ne stocke que la référence d'un secret lu ailleurs (Secret Kubernetes ou variable d'environnement).

**Architecture :** entité `Connexion` par application ; interface `SecretProvider` (implémentations `env` et `k8s`) ; deux exécuteurs `SqlScriptExecutor` et `SshExecutor` bâtis sur `ExecutorSupport` comme `ShellExecutor`/`HttpExecutor`, chacun derrière un drapeau `scheduler.<type>.enabled` ; contrôleur REST `ConnexionController` avec audit.

**Tech Stack :** Java 21, Spring Boot 3.4, JPA/Flyway (H2 `MODE=PostgreSQL` en test), JDBC (`postgresql` déjà là, ajout `mysql-connector-j` et `ojdbc11` gérés par le BOM Spring Boot), Apache MINA SSHD `org.apache.sshd:sshd-core:2.14.0`, Fabric8 (déjà là), JUnit 5, Mockito.

**Spec :** `docs/superpowers/specs/2026-11-09-connexions-sql-ssh-design.md`

## Global Constraints

- Migration `V9__connexions.sql` (renuméroter à la fusion si `V9` est pris) ; ne jamais modifier une ancienne migration ; SQL compatible H2 `MODE=PostgreSQL` et PostgreSQL.
- Contrôleur mappé sur `/api/v1/connexions` **et** `/api/connexions`.
- Aucune valeur de secret dans la base, l'audit, l'instantané `chain_version`, une réponse d'API, un log ou la sortie d'un run ; jamais de `taskPayload` dans l'audit.
- SQL : liens nommés `:NOM` liés en paramètres du `PreparedStatement`, jamais de substitution de texte. SSH : variables via l'entrée standard de `sh -s`, empreinte de clé d'hôte `hostKeySha256` obligatoire.
- Transitions d'état des runs uniquement par `ExecutorSupport` (`start`, `succeed`, `fail`) → `RunStateService` ; ne pas réintroduire de mise à jour d'état dans une transaction englobante.
- Audit via `AuditService.record(action, target, who, details)`, cible `connexion <id>`, actions `CREATE_CONNEXION`, `UPDATE_CONNEXION`, `DELETE_CONNEXION`.
- ACL par application : `AppAuth.assertRead(Application)` en lecture, `assertOperate(Application)` en écriture.
- Drapeaux (défaut `false`) : `scheduler.sql.enabled`, `scheduler.ssh.enabled` (`@ConditionalOnProperty` comme `K8sJobExecutor`). Désactivé, `RunScheduler` échoue déjà le run avec « Aucun exécuteur disponible pour le type … » : ne rien ajouter.
- Tout le texte (code, commentaires, messages, docs) en français. Tests : `mvn test -Dtest=<Classe>` (H2, pas de Postgres).

## Review Focus

- Mot de passe contenant `'`, `;`, `:` ou un saut de ligne (SSH `export`, SQL) : valeur exacte transmise, jamais interprétée → tests Tâches 4 et 6.
- Secret présent dans le message d'une exception JDBC ou SSH (URL, « authentication failed for user … ») : masqué dans les détails du run → tests Tâches 5 et 6.
- `:NOM` à l'intérieur d'un littéral `'12:30'`, d'un commentaire `-- :X` ou d'un cast PostgreSQL `x::int` : pas un lien → test Tâche 4.
- `secretRef` introuvable (env absente, Secret ou clé K8s absents) : le run échoue avec un message qui nomme la référence, sans valeur → tests Tâches 2, 5, 6.
- Suppression d'une connexion encore référencée, `taskPayload` non JSON ou sans champ `connexion` : 409 / échec propre du run, pas d'exception brute → tests Tâches 3, 5.

---

### Task 1 : Domaine, migration et types de job

**Files :**
- Create: `src/main/resources/db/migration/V9__connexions.sql`
- Create: `src/main/java/com/homelab/app/domain/Connexion.java`, `ConnexionType.java`
- Create: `src/main/java/com/homelab/app/repository/ConnexionRepository.java`
- Modify: `src/main/java/com/homelab/app/domain/JobType.java` (ajouter `SQL_SCRIPT`, `SSH`)
- Modify: `src/main/java/com/homelab/app/scheduler/ChainDesignValidator.java:201` (message : « SHELL, HTTP, K8S_JOB, SQL_SCRIPT ou SSH »)
- Test: `src/test/java/com/homelab/app/ConnexionRepositoryTest.java`

**Interfaces :**
- Produces: `enum ConnexionType { JDBC, SSH }` ; entité `Connexion` (`Long id`, `Application application`, `String name`, `ConnexionType type`, `String host`, `Integer port`, `String username`, `String secretRef`, `String options`, `Instant createdAt`, `Instant updatedAt`, getters/setters) ; `ConnexionRepository extends JpaRepository<Connexion, Long>` avec `List<Connexion> findByApplicationIdOrderByName(Long applicationId)`, `Optional<Connexion> findByApplicationIdAndName(Long applicationId, String name)`, `boolean existsByApplicationIdAndName(Long applicationId, String name)`.

- [ ] **Step 1: test `ConnexionRepositoryTest`** (`@SpringBootTest`) : `enregistreEtRelitParApplicationEtNom` (assert `findByApplicationIdAndName` renvoie la connexion, `secretRef` et `options` conservés) et `nomUniqueParApplication` (second `save` du même nom dans la même application → `DataIntegrityViolationException` ; même nom dans une autre application → OK). Créer l'application de test comme les autres tests (`ApplicationRepository`).
- [ ] **Step 2: lancer** `mvn test -Dtest=ConnexionRepositoryTest` → échec de compilation.
- [ ] **Step 3: migration** : table `connexion` (`id` identité, `application_id` FK NOT NULL vers `application` `ON DELETE CASCADE`, `name varchar(128)`, `type varchar(8)`, `host varchar(255)`, `port integer`, `username varchar(128)`, `secret_ref varchar(255)`, `options text`, `created_at`/`updated_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, `UNIQUE (application_id, name)`). Entité, enum, repository, valeurs de `JobType`, message du validateur. `@PrePersist/@PreUpdate` pour les dates (suivre le style de `Variable`/`AuditLog`).
- [ ] **Step 4: lancer** `mvn test -Dtest=ConnexionRepositoryTest` → PASS ; puis `mvn test` (suite complète) → verte.
- [ ] **Step 5: commit** `feat: entité Connexion, migration V9, types SQL_SCRIPT et SSH`.

### Task 2 : SecretProvider et masquage des secrets de connexion

**Files :**
- Create: `src/main/java/com/homelab/app/scheduler/secrets/SecretProvider.java`, `EnvSecretProvider.java`, `K8sSecretProvider.java`, `SecretIntrouvableException.java`, `SecretsConfig.java`
- Modify: `src/main/java/com/homelab/app/scheduler/SchedulerProperties.java` (classe `Secrets { String provider = "env"; }` + getter `getSecrets()`, exposé en `scheduler.secrets.provider`)
- Modify: `src/main/java/com/homelab/app/scheduler/run/ExecutorSupport.java` (ajouter `ajouterSecrets`)
- Modify: `src/main/resources/application.properties` (`scheduler.secrets.provider=env`)
- Test: `src/test/java/com/homelab/app/scheduler/secrets/SecretProviderTest.java`, `src/test/java/com/homelab/app/scheduler/run/ExecutorSupportSecretsTest.java`

**Interfaces :**
- Produces: `interface SecretProvider { String resolve(String ref); }` ; `class SecretIntrouvableException extends RuntimeException` (message : `"Secret introuvable : <ref>"`, jamais de valeur) ; `EnvSecretProvider(Function<String,String> env)` (constructeur public pour test, constructeur par défaut sur `System::getenv`) ; `K8sSecretProvider(KubernetesClient client, String namespace)` (`ref` = `nom/clé`, valeur base64 décodée UTF-8 ; `ref` mal formée → `IllegalArgumentException`) ; `protected void ExecutorSupport.ajouterSecrets(Run run, java.util.Collection<String> valeurs)` fusionne dans `secretsInjectes` du run (crée l'entrée si absente) pour que `succeed`/`fail` les masquent (forme brute et échappée JSON, via `secretsDuRun`).
- `SecretsConfig` : `@Bean SecretProvider` selon `scheduler.secrets.provider` (`env` | `k8s`) ; `k8s` sans `scheduler.k8s.enabled=true` → `IllegalStateException("scheduler.secrets.provider=k8s exige scheduler.k8s.enabled=true")` au démarrage ; fournir un `KubernetesClient` dédié (`new KubernetesClientBuilder().build()`) uniquement pour `k8s`, sans toucher à celui de `K8sJobExecutor`.

- [ ] **Step 1: tests** `SecretProviderTest` : `envResoutUneVariable` (fonction simulée renvoyant `"s3'cret;:"` pour `DB_PWD`, assert égalité exacte), `envAbsenteLeveSecretIntrouvable` (message contient `DB_PWD`, pas de valeur), `k8sResoutNomSlashCle` (Mockito `RETURNS_DEEP_STUBS` sur `KubernetesClient`, `client.secrets().inNamespace("app0000").withName("db").get()` renvoie un `Secret` dont `data` = `{"pwd": base64("abc")}` → `"abc"`), `k8sSecretOuCleAbsents` (→ `SecretIntrouvableException`), `k8sRefMalformee` (`"sansbarre"` → `IllegalArgumentException`). `ExecutorSupportSecretsTest` : sous-classe de test minimale d'`ExecutorSupport` (mocks `RunStateService`, `VariableService`) ; `ajouterSecrets(run, Set.of("tr0p-secret"))` puis `succeed(run, 0, "ref", "sortie tr0p-secret fin")` → `markTerminal` reçoit `"sortie *** fin"` (capturer l'argument).
- [ ] **Step 2: lancer** `mvn test -Dtest='SecretProviderTest,ExecutorSupportSecretsTest'` → échec.
- [ ] **Step 3: implémenter** les classes ci-dessus.
- [ ] **Step 4: lancer** les deux classes → PASS ; `mvn test` → verte.
- [ ] **Step 5: commit** `feat: SecretProvider (env, Kubernetes) et masquage des secrets de connexion`.

### Task 3 : API des connexions (CRUD, audit, garde de suppression)

**Files :**
- Create: `src/main/java/com/homelab/app/web/ConnexionController.java`
- Create: `src/main/java/com/homelab/app/scheduler/ConnexionService.java`
- Test: `src/test/java/com/homelab/app/ConnexionControllerTest.java`

**Interfaces :**
- Consumes: `ConnexionRepository`, `ApplicationRepository`, `JobRepository` (liste des jobs d'une application : réutiliser la méthode existante, sinon ajouter `List<Job> findByApplicationId(Long)`), `AppAuth`, `AuditService`, `ConflictException`, `ResourceNotFoundException`.
- Produces: `ConnexionService` — `Connexion resoudre(Long applicationId, String name)` (lève `IllegalArgumentException("Connexion introuvable : <name>")`), `List<String> jobsReferencant(Connexion c)` (noms des jobs `SQL_SCRIPT`/`SSH` de l'application dont le `taskPayload` JSON a `connexion` == nom ; payload non JSON ignoré) ; `ConnexionController` : `@RequestMapping({"/api/v1/connexions", "/api/connexions"})`, records `ConnexionRequest(@NotNull Long applicationId, @NotBlank String name, @NotNull ConnexionType type, String host, Integer port, String username, String secretRef, String options)` et `ConnexionView` (mêmes champs + `id`), jamais de valeur de secret ; routes `GET ?applicationId=`, `GET /{id}`, `POST`, `PUT /{id}`, `DELETE /{id}` (le `POST /{id}/test` vient en Tâche 7).
- Règles : `name` au format `[A-Za-z0-9_.-]{1,128}` (400 sinon) ; nom déjà pris dans l'application → 409 ; `options` doit être du JSON valide (400) et, pour `SSH`, contenir `hostKeySha256` non vide (400) ; pour `JDBC`, contenir `url` commençant par `jdbc:` (400) ; le changement d'`applicationId` à la modification est refusé (400) ; suppression refusée 409 `"Connexion utilisée par le(s) job(s) : a, b"` ; audit `details` = noms de champs modifiés, **jamais** `secretRef` ni `options`.

- [ ] **Step 1: tests** `ConnexionControllerTest` (MockMvc, motif des autres `*ControllerTest`) : `creeEtLitSansValeurDeSecret` (POST puis GET : réponse contient `secretRef` fourni, aucune clé `password`/`secret`), `doubleMapping` (`/api/v1/connexions/{id}` et `/api/connexions/{id}` → 200), `nomDuplique409`, `optionsJdbcSansUrl400`, `optionsSshSansEmpreinte400`, `suppressionRefuseeSiUnJobLaReference409` (job `SQL_SCRIPT` avec `{"connexion":"prod"}` → 409, message nomme le job) puis `suppressionOkSansReference`, `auditSansSecretNiOptions` (une entrée `CREATE_CONNEXION` cible `connexion <id>`, `details` ne contient ni la valeur de `secretRef` ni l'URL JDBC).
- [ ] **Step 2: lancer** `mvn test -Dtest=ConnexionControllerTest` → échec.
- [ ] **Step 3: implémenter** service et contrôleur (valider avant d'écrire ; `@Transactional` sur les écritures ; contrôle d'accès avant toute lecture de donnée, comme `VariableController`).
- [ ] **Step 4: lancer** → PASS ; `mvn test` → verte.
- [ ] **Step 5: commit** `feat: API REST des connexions avec audit et garde de suppression`.

### Task 4 : Analyseur de scripts SQL (séparation et liens nommés)

**Files :**
- Create: `src/main/java/com/homelab/app/scheduler/run/sql/SqlScriptParser.java`
- Test: `src/test/java/com/homelab/app/scheduler/run/sql/SqlScriptParserTest.java`

**Interfaces :**
- Produces: `record SqlStatement(String sql, List<String> params)` ; `static List<SqlStatement> SqlScriptParser.analyser(String script)` : découpe en instructions et remplace chaque lien `:NOM` par `?`, `params` = noms dans l'ordre d'apparition (un nom répété apparaît plusieurs fois). Règles : `;` en fin de ligne (suivi uniquement d'espaces) sépare ; ignorés (ni séparateur ni lien) : littéraux `'…'` (apostrophe doublée `''` incluse), identifiants `"…"`, commentaires `-- …` et `/* … */`, cast `::` ; un lien est `:` suivi de `[A-Z_][A-Z0-9_]{0,79}` ; instructions vides supprimées ; espaces de début/fin retirés.

- [ ] **Step 1: tests** (un par ligne) : `deuxInstructions` (`"SELECT 1;\nSELECT 2;"` → 2) ; `pointVirguleDansUnLitteralNeSepare` (`"SELECT 'a;\nb';"` → 1, texte intact) ; `lienRemplaceParPointInterrogation` (`"SELECT * FROM t WHERE d = :DATE_PRODUCTION"` → `sql` avec `?`, `params == ["DATE_PRODUCTION"]`) ; `lienRepeteDansLOrdre` (`:A … :B … :A` → `[A,B,A]`) ; `deuxPointsDansUnLitteral` (`"SELECT '12:30'"` → aucun param) ; `deuxPointsDansUnCommentaire` (`"-- :X\nSELECT 1"` → aucun param, commentaire conservé tel quel) ; `castPostgres` (`"SELECT x::int"` → aucun param) ; `apostropheDoublee` (`"SELECT 'l''a;b'"` → 1 instruction) ; `scriptVideOuBlanc` (→ liste vide).
- [ ] **Step 2: lancer** `mvn test -Dtest=SqlScriptParserTest` → échec.
- [ ] **Step 3: implémenter** `analyser` par automate à états (normal, littéral, identifiant, commentaire ligne, commentaire bloc), un seul parcours.
- [ ] **Step 4: lancer** → PASS.
- [ ] **Step 5: commit** `feat: analyseur de scripts SQL (instructions et liens nommés)`.

### Task 5 : Exécuteur SQL_SCRIPT

**Files :**
- Modify: `pom.xml` (dépendances `com.mysql:mysql-connector-j` et `com.oracle.database.jdbc:ojdbc11`, `scope runtime`, versions du BOM Spring Boot)
- Create: `src/main/java/com/homelab/app/scheduler/run/executors/SqlScriptExecutor.java`
- Modify: `SchedulerProperties.java` (`Sql { boolean enabled=false; }`, `getSql()`), `application.properties` (`scheduler.sql.enabled=false`)
- Modify: `src/test/resources/application.properties` (`scheduler.sql.enabled=true`, `scheduler.secrets.provider=env`)
- Test: `src/test/java/com/homelab/app/SqlScriptExecutorTest.java`

**Interfaces :**
- Consumes: `ExecutorSupport` (`start`, `variables`, `ajouterSecrets`, `succeed(run, exitCode, outputRef, details, max, fluxDeborde)`, `fail`), `ConnexionService.resoudre`, `SecretProvider.resolve`, `SqlScriptParser.analyser`.
- Produces: `@Component @ConditionalOnProperty(name="scheduler.sql.enabled", havingValue="true") class SqlScriptExecutor extends ExecutorSupport implements RunExecutor`, `type()` = `SQL_SCRIPT`, pool de threads `workerThreads` comme `HttpExecutor`, registre `Map<Long, Statement>` pour `abort`.
- Comportement de `dispatch` : `start(run)` sinon retour ; payload JSON `{"connexion","sql","maxRows"}` (`maxRows` défaut 100) — payload non JSON, sans `connexion` ou sans `sql` → `fail(run, null, "Payload SQL_SCRIPT invalide : …")` ; connexion de l'application du job (type `JDBC` exigé) ; mot de passe = `secretProvider.resolve(secretRef)` si `secretRef` non nul, puis `ajouterSecrets(run, Set.of(mdp))` **avant** toute connexion ; `DriverManager.getConnection(options.url, props)` avec `user` = `username`, `password`, plus `options.driverProps` ; `autoCommit=false` ; chaque instruction via `PreparedStatement`, `setQueryTimeout(timeoutSeconds)`, liens liés avec `variables(run).get(nom)` (nom absent → `fail` « Variable inconnue : NOM » sans rien exécuter, rollback) ; `SELECT` (résultat non nul) → lignes tabulées (en-tête puis `maxRows` lignes, valeurs séparées par tabulation), sinon `"N ligne(s) modifiée(s)"` ; commit à la fin → `succeed(run, 0, "sql", sortie, 24_000, false)` ; toute exception → rollback + `fail(run, null, message)` (le masquage vient d'`ExecutorSupport`) ; `SecretIntrouvableException` → `fail` avec son message. `abort(run)` : `Statement.cancel()` puis fermeture, renvoie `true` si un statement était en cours.

- [ ] **Step 1: tests** `SqlScriptExecutorTest` (`@SpringBootTest`, base cible = une autre base H2 en mémoire `jdbc:h2:mem:cible;DB_CLOSE_DELAY=-1`, mot de passe fourni par le `SecretProvider` simulé `@MockBean` ou par variable d'environnement de test via `EnvSecretProvider` à fonction injectée ; créer la connexion, le job et le run directement par les repositories, puis `executor.dispatch(run)` et attendre l'état terminal avec une boucle bornée (≤ 10 s) sur `RunRepository`) : `creeInsereEtSelectionne` (script `CREATE TABLE …; INSERT …; SELECT …` → `DONE_OK`, détails contiennent la ligne), `lienNommeLieAUneVariable` (`WHERE d = :DATE_PRODUCTION` retrouve la ligne de la date de production), `variableInconnueEchoueSansRienExecuter` (`:INCONNUE` → `DONE_KO`, table non créée), `erreurSqlFaitRollback` (`INSERT` valide puis instruction invalide → `DONE_KO`, aucune ligne insérée), `secretAbsentDesDetails` (mot de passe `tr0p-secret` inclus volontairement dans le message d'erreur via une URL de pilote invalide contenant le secret en propriété → détails ne contiennent pas `tr0p-secret`), `secretRefIntrouvable` (→ `DONE_KO`, message nomme la référence, pas de valeur), `payloadNonJson`, `connexionDUneAutreApplication` (→ `DONE_KO` « Connexion introuvable »), `maxRowsLimite` (5 lignes, `maxRows=2` → 2 lignes + en-tête).
- [ ] **Step 2: lancer** `mvn test -Dtest=SqlScriptExecutorTest` → échec.
- [ ] **Step 3: implémenter** l'exécuteur, ajouter les dépendances et propriétés.
- [ ] **Step 4: lancer** → PASS ; `mvn test` → verte.
- [ ] **Step 5: commit** `feat: exécuteur SQL_SCRIPT (JDBC, liens nommés, secrets par référence)`.

### Task 6 : Exécuteur SSH

**Files :**
- Modify: `pom.xml` (`org.apache.sshd:sshd-core:2.14.0`, compile ; l'embarqué de test est la même dépendance)
- Create: `src/main/java/com/homelab/app/scheduler/run/executors/SshExecutor.java`
- Modify: `SchedulerProperties.java` (`Ssh { boolean enabled=false; }`, `getSsh()`), `application.properties` (`scheduler.ssh.enabled=false`), `src/test/resources/application.properties` (`scheduler.ssh.enabled=true`)
- Test: `src/test/java/com/homelab/app/SshExecutorTest.java`

**Interfaces :**
- Consumes: mêmes que Tâche 5.
- Produces: `@Component @ConditionalOnProperty(name="scheduler.ssh.enabled", havingValue="true") class SshExecutor extends ExecutorSupport implements RunExecutor`, `type()` = `SSH`, plus `static String citer(String valeur)` (publique pour test : entoure d'apostrophes, `'` → `'\''`) et `static String empreinte(java.security.PublicKey cle)` (`"SHA256:" + base64 sans padding du SHA-256 de la clé encodée SSH`, format `ssh-keygen -l`).
- Comportement : payload `{"connexion","command"}` (mêmes échecs propres que Tâche 5) ; connexion de type `SSH` exigée, `options.hostKeySha256` et `options.auth` (`PASSWORD`|`KEY`) ; secret résolu puis `ajouterSecrets` avant toute connexion ; `SshClient` MINA avec `ServerKeyVerifier` qui n'accepte que l'empreinte attendue (sinon échec « Empreinte de clé d'hôte inattendue ») ; auth mot de passe ou clé privée PEM (`ClientIdentityLoader`/`SecurityUtils`) ; canal `exec` de `sh -s` ; on écrit sur son entrée standard une ligne `export NOM=<citer(valeur)>` par variable de `variables(run)` (noms validés par `VariableService.NAME_PATTERN`, les autres ignorés) puis la commande puis `exit` ; sortie standard + erreur capturées (tampon borné `24_000 + margeSecrets(run)`, `fluxDeborde` si dépassé) ; code de sortie 0 → `succeed(run, 0, "ssh", sortie, 24_000, deborde)`, sinon `fail(run, code, sortie, …)` ; délai `timeoutSeconds` → fermeture du canal et `fail` « Délai dépassé » ; `abort` ferme le canal/la session.

- [ ] **Step 1: tests** `SshExecutorTest` : serveur MINA embarqué (`SshServer.setUpDefaultServer()`, port 0, `SimpleGeneratorHostKeyProvider`, `PasswordAuthenticator` accepte `tr0p-secret`, `ShellFactory`/`CommandFactory` qui exécute `sh -s` localement via `ProcessBuilder`) : `citerProtegeLesApostrophes` (`citer("a'b")` == `"'a'\\''b'"`) ; `commandeReussie` (`echo bonjour` → `DONE_OK`, détails `bonjour`) ; `codeDeSortieNonNul` (`exit 3` → `DONE_KO`, `exitCode` 3) ; `variableVueParLeScript` (`echo $DATE_PRODUCTION` retrouve la date ; valeur de variable `a'b;$(x)` renvoyée telle quelle, jamais interprétée) ; `mauvaiseEmpreinteRefusee` (→ `DONE_KO` « Empreinte de clé d'hôte inattendue », commande non exécutée) ; `secretMasqueDansLaSortie` (`echo` du mot de passe injecté en variable secrète ou lu → `***`) ; `secretRefIntrouvable` ; `delaiDepasse` (`sleep 5` avec `timeoutSeconds=1` → `DONE_KO`).
- [ ] **Step 2: lancer** `mvn test -Dtest=SshExecutorTest` → échec.
- [ ] **Step 3: implémenter** l'exécuteur.
- [ ] **Step 4: lancer** → PASS ; `mvn test` → verte.
- [ ] **Step 5: commit** `feat: exécuteur SSH (empreinte d'hôte obligatoire, variables par entrée standard)`.

### Task 7 : Test de connexion, RBAC, documentation

**Files :**
- Modify: `src/main/java/com/homelab/app/scheduler/ConnexionService.java` (ajouter `TestResult tester(Connexion c)`), `ConnexionController.java` (route `POST /{id}/test`)
- Modify: `k8s/rbac.yaml` (Role + RoleBinding `scheduler-secrets`)
- Modify: `docs/RUNBOOK-APP0000.md`, `CLAUDE.md`
- Test: ajouts dans `ConnexionControllerTest.java`

**Interfaces :**
- Produces: `record TestResult(boolean ok, String message)` ; `POST /connexions/{id}/test` → 200 `{ok, message}` (échec de connexion = 200 avec `ok=false`, message sans secret ; jamais 500) ; exige `auth.assertOperate`. JDBC : ouvre la connexion et `isValid(5)` ; SSH : se connecte, vérifie l'empreinte et s'authentifie sans exécuter de commande. Si le drapeau du type est désactivé, `ok=false` « Type désactivé : scheduler.<sql|ssh>.enabled ». Les deux tests partagent le code de connexion avec les exécuteurs (extraire des méthodes d'ouverture de connexion réutilisées par `SqlScriptExecutor` et `SshExecutor`, sans changer leur comportement : les tests des Tâches 5 et 6 doivent rester verts).
- `k8s/rbac.yaml` : `Role` `scheduler-secrets` (namespace `app0000`, `apiGroups [""]`, `resources ["secrets"]`, `verbs ["get"]`) et `RoleBinding` vers le compte `scheduler`. Aucun `list` ni valeur de secret.

- [ ] **Step 1: tests** dans `ConnexionControllerTest` : `testJdbcReussi` (base H2 cible → `ok=true`), `testJdbcEchecSansSecret` (URL invalide + secret `tr0p-secret` → `ok=false`, corps sans `tr0p-secret`), `testSshEmpreinteInattendue` (serveur MINA de la Tâche 6 → `ok=false`), `testTypeDesactive` (drapeau coupé par `@TestPropertySource` → `ok=false`), `testExigeLeDroitDEcriture` (mode sécurité activé comme dans les tests d'ACL existants → 403 pour un lecteur).
- [ ] **Step 2: lancer** `mvn test -Dtest=ConnexionControllerTest` → échec des nouveaux tests.
- [ ] **Step 3: implémenter** ; ajouter RBAC ; documenter : `docs/RUNBOOK-APP0000.md` (section « Connexions et secrets » : modèle `kubectl create secret generic db-prod --from-literal=pwd='…' -n app0000` à exécuter par l'exploitant, référence `db-prod/pwd`, drapeaux, `scheduler.secrets.provider=k8s`) ; `CLAUDE.md` (section Modèle/Moteur : types `SQL_SCRIPT`/`SSH`, entité Connexion, `SecretProvider`, règle « jamais de secret en base », migration `V9`).
- [ ] **Step 4: lancer** `mvn test` (suite complète) → verte.
- [ ] **Step 5: commit** `feat: test de connexion, RBAC des secrets et documentation`.

---

## Auto-revue

- Couverture de la spec : §5.1 → T1 ; §5.2 → T2 + rbac/runbook T7 ; §5.3 → T3 + T7 (`test`) ; §5.4 → T4, T5 ; §5.5 → T6 ; §5.6 → tests de chaque tâche ; contraintes §3 → Global Constraints.
- Écart assumé avec la spec : le message d'un type désactivé est celui, existant, de `RunScheduler` (« Aucun exécuteur disponible pour le type … »). La validation de publication de la spec §5.4 (« contrôle d'existence de la connexion à la publication ») est **reportée** : le contrôle se fait au run (T5/T6), pour ne pas toucher à `ChainDesignValidator` au-delà du message du type.
- Cohérence des noms : `SecretProvider.resolve`, `ExecutorSupport.ajouterSecrets`, `ConnexionService.resoudre`/`jobsReferencant`/`tester`, `SqlScriptParser.analyser`, `SshExecutor.citer`/`empreinte` utilisés à l'identique dans toutes les tâches.
