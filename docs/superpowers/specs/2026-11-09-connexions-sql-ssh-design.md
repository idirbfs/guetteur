# Connexions, SQL_SCRIPT et SSH — conception

Date : 2026-11-09. Statut : en attente d'approbation. Premier chantier des nouveaux types de job
(ordre convenu : Connexion + SQL_SCRIPT + SSH, puis SFTP, FILE_WATCH, EMAIL, sous-chaîne, MESSAGE/DOCKER).
Ce document couvre le **back** ; l'écran Connexions et les formulaires de job du front (dépôt séparé) feront
une PR distincte.

## 1. Intention

Le demandeur veut que l'ordonnanceur exécute de vraies tâches contre des bases de données (MySQL, PostgreSQL,
Oracle) et des machines distantes (SSH). Aujourd'hui un job est SHELL, HTTP ou K8S_JOB, et un secret est une
variable stockée en clair (`var_value`) et seulement masquée à la lecture. Un mot de passe de base ou une clé
privée SSH ne doit **jamais** être stocké dans la base de l'ordonnanceur. La solution : une entité
**Connexion** réutilisable qui ne porte qu'une **référence** vers le secret ; la valeur est lue ailleurs, à
l'exécution.

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs : Connexion nommée par application (JDBC ou SSH) ; types de job `SQL_SCRIPT` et `SSH` ; lecture des
secrets par une interface `SecretProvider` (Kubernetes en production, variables d'environnement en
développement et en test) ; audit et masquage des sorties ; drapeaux d'activation par type.

Non-objectifs (cette tranche) : blocs PL/SQL ou procédures à délimiteur `/` ; tunnels SSH et rebond ;
authentification Kerberos ; pool de connexions JDBC partagé ; écran front ; versions des connexions ; SFTP
(tranche suivante, il réutilisera la Connexion SSH).

Anti-objectifs (un échec même si « ça marche ») : une valeur de secret dans la base, l'audit, l'instantané
`chain_version`, une réponse d'API, un log ou la sortie d'un run ; un SQL ou une commande construits par
substitution de texte avec des variables (injection) ; une connexion SSH qui accepte n'importe quelle clé
d'hôte.

## 3. Contraintes du projet à respecter

- Nouvelle migration `V<n>__*.sql` (jamais modifier les anciennes), SQL compatible H2 `MODE=PostgreSQL` et
  PostgreSQL. Numéro : `V9` si rien d'autre n'est fusionné avant (le placement libre des boîtes et les agents
  gelés visent aussi `V9`) ; renuméroter au moment de la fusion.
- Contrôleur mappé sur `/api/v1/connexions` **et** `/api/connexions`.
- Transitions d'état des runs uniquement par `RunStateService` ; les exécuteurs réutilisent le gabarit de
  `ShellExecutor`/`HttpExecutor` (`start`, `succeed`, `fail`, `renderPayload`, masquage des secrets).
- Audit via `AuditService`, cible `connexion <id>`, jamais de valeur de secret ni de `taskPayload`.
- ACL par application (`AppAuth`) ; tout en français.
- Une Connexion n'est rattachée à aucune chaîne : elle ne bumpe pas `chain.version` et ne passe pas par la
  publication de conception.

## 4. Approches envisagées

Secrets : **A** variable d'environnement du pod (simple, redémarrage pour tout changement) ; **B** lecture du
Secret Kubernetes à l'exécution via Fabric8 (pas de redémarrage, droit RBAC `get secrets`, suppose
`scheduler.k8s.enabled`) ; **C** Vault (service à installer, trop lourd pour l'instant). **Choix du
demandeur : B en production + A en développement/test, derrière une interface `SecretProvider`**, ce qui
permet d'ajouter Vault plus tard sans toucher au reste.

Types : un seul `SQL_SCRIPT` JDBC (dialecte déduit de l'URL de la connexion) plutôt que trois types
séparés ; un `SSH` pour une commande distante. (Décision du demandeur lors du cadrage.)

## 5. Conception

### 5.1 Modèle

Table `connexion` : `id`, `application_id` (FK), `name` (unique par application, même format que les noms de
job), `type` (`JDBC` | `SSH`), `host`, `port`, `username`, `secret_ref` (texte, nul si pas de secret),
`options` (texte JSON : voir ci-dessous), `created_at`, `updated_at`. Aucune colonne ne contient de secret.

- JDBC : `options = {"url":"jdbc:postgresql://hôte:5432/base", "driverProps":{…non secrets…}}`. `host`/`port`
  ne servent pas ; l'URL fait foi. Le secret est le mot de passe.
- SSH : `options = {"hostKeySha256":"SHA256:…", "auth":"PASSWORD"|"KEY"}`. Le secret est le mot de passe ou la
  clé privée (PEM).

`JobType` gagne `SQL_SCRIPT` et `SSH` (la colonne `type` est un `varchar(16)` sans contrainte : aucune
migration pour cela).

### 5.2 SecretProvider

`interface SecretProvider { String resolve(String ref); }`, exception `SecretIntrouvableException`.
- Implémentation `env` : `ref` = nom de variable d'environnement.
- Implémentation `k8s` : `ref` = `nomDuSecret/clé`, lue dans `scheduler.k8s.namespace` via Fabric8, valeur
  décodée base64. Pas de cache (lecture à chaque run : un secret tourné est pris en compte tout de suite).
- Choix par `scheduler.secrets.provider=env|k8s` (défaut `env`). Le provider `k8s` exige
  `scheduler.k8s.enabled=true`, sinon échec au démarrage avec message clair.
- Les valeurs résolues sont ajoutées à l'ensemble des secrets à masquer dans la sortie du run (extension de
  `VariableService.secretValues` ou équivalent côté exécuteur).

Livrables d'exploitation (sans aucune valeur) : dans `k8s/rbac.yaml`, `Role` + `RoleBinding` en lecture
seule (`get`) sur les Secrets du namespace pour le compte de service de l'application ; dans
`docs/RUNBOOK-APP0000.md`, la commande modèle `kubectl create secret generic … --from-literal=…` que le
demandeur exécute lui-même.

### 5.3 API des connexions

`ConnexionController` : `GET /connexions?applicationId=`, `GET /connexions/{id}`, `POST`, `PUT /{id}`,
`DELETE /{id}`, `POST /{id}/test`. Lecture : renvoie `secretRef` (une référence n'est pas un secret) mais
jamais de valeur. Suppression refusée (409) si un job `SQL_SCRIPT`/`SSH` de l'application la référence (balayage
des `taskPayload` de l'application). `test` ouvre la connexion (JDBC : `isValid` ; SSH : authentification),
renvoie succès ou message d'erreur sans secret ; exige le droit d'écriture sur l'application. Audit :
`CREATE_CONNEXION`, `UPDATE_CONNEXION`, `DELETE_CONNEXION`, cible `connexion <id>`, champs modifiés sans
valeur de secret.

### 5.4 Job SQL_SCRIPT

`taskPayload` = JSON `{"connexion":"prod-db","sql":"…","maxRows":100}`. Une connexion citée doit exister dans
**l'application du job** (sinon le run échoue avec un message ; la validation de la publication ajoutera le
même contrôle).

- Plusieurs instructions séparées par `;` en fin de ligne (séparateur simple, hors littéraux et
  commentaires). Pas de PL/SQL en v1.
- **Variables : liens nommés `:NOM`** (jamais de substitution de texte) liées en paramètres du
  `PreparedStatement` ; seules les variables résolues par `VariableService.resolve` sont acceptées, un nom
  inconnu fait échouer le run (comme `UnknownVariableException` pour HTTP). Un `:` dans un littéral ou un
  commentaire n'est pas un lien.
- Exécution dans une transaction (autocommit désactivé), `commit` à la fin, `rollback` sur erreur (les DDL
  MySQL/Oracle valident implicitement : limite documentée). Délai = `timeoutSeconds` du job via
  `Statement.setQueryTimeout`.
- Sortie du run : pour un `SELECT`, les `maxRows` premières lignes en texte tabulé ; pour une mise à jour, le
  nombre de lignes. Coupée à `MAX_BODY`, secrets masqués. Réussi si aucune exception.
- `abort` : `Statement.cancel()` puis fermeture de la connexion.
- Pilotes ajoutés au `pom.xml` : `mysql-connector-j`, `ojdbc11` (PostgreSQL déjà présent). Drapeau
  `scheduler.sql.enabled` (défaut `false`) ; désactivé, le run échoue avec « type SQL_SCRIPT désactivé ».

### 5.5 Job SSH

`taskPayload` = JSON `{"connexion":"srv-batch","command":"…"}`. Bibliothèque : **Apache MINA SSHD** (client
maintenu).

- Vérification de la clé d'hôte par empreinte `hostKeySha256` **obligatoire** dans la connexion ; une
  empreinte différente fait échouer le run. Jamais d'acceptation aveugle.
- Les variables ne passent ni dans la ligne de commande ni par `SendEnv` (souvent refusé par le serveur) :
  l'exécuteur lance `sh -s` et écrit sur son entrée standard des lignes `export NOM='valeur'` (valeurs
  protégées par apostrophes) suivies de la commande. Les secrets n'apparaissent donc pas dans la liste des
  processus distants.
- Sortie standard et d'erreur capturées, secrets masqués, coupées à `MAX_BODY` ; code de sortie 0 = succès.
  Délai = `timeoutSeconds` ; `abort` ferme le canal.
- Drapeau `scheduler.ssh.enabled` (défaut `false`).

### 5.6 Tests

Unitaires : séparateur d'instructions, analyseur de liens `:NOM`, citation shell, `SecretProvider` env et k8s
(client Fabric8 simulé). Intégration H2 : `SQL_SCRIPT` réel sur la base H2 en mémoire (création, insertion,
sélection, erreur avec rollback, variable liée, nom inconnu). SSH : serveur MINA SSHD embarqué pour les tests
(succès, mauvaise empreinte, code de sortie non nul, masquage). Contrôleur : double mapping, secrets absents
des réponses et de l'audit, 409 de suppression, droits par application. Un test d'architecture vérifie
qu'aucune réponse ni entrée d'audit ne contient la valeur d'un secret de test.

## 6. Ce qui est laissé au réalisateur

Nommage exact des classes et des paquets ; format précis de la sortie tabulée ; messages d'erreur ; choix du
serveur SSH de test ; ordre des tâches du plan.

## 7. Décisions du réalisateur (à relire)

- Connexion rattachée à l'application, pas globale (cohérent avec les ACL par application).
- Référence par **nom** dans `taskPayload`, sans clé étrangère sur `job` (évite de toucher à la
  publication de conception, à l'instantané et à l'audit des jobs) ; contrôle d'existence au run, garde de
  suppression par balayage.
- Liens `:NOM` plutôt que substitution `{{NOM}}` pour SQL (anti-injection) ; entrée standard de `sh -s` pour
  SSH.
- `POST /connexions/{id}/test` inclus dès la v1 pour diagnostiquer sans lancer un job.
- Transaction unique par script SQL.

## 8. Addendum (revue finale, 2026-11-09)

Décidé après la revue de la branche, non prévu à l'origine :
- **Secrets cloisonnés par application** : le nom du secret d'une connexion commence par le code de
  l'application suivi de `-` ou `_` (`ConnexionService.problemeDeReference`). Contrôlé à la création/modification
  (400) et refait à chaque run et test (`verifierPourUsage`), sans lire le secret en cas d'écart.
- **Options assainies** : aucun champ de secret (`password`, `pwd`, `token`, clé privée…) ni mot de passe dans
  l'URL ; options de pilote dangereuses refusées (`allowLoadLocalInfile`, `autoDeserialize`, `socketFactory`,
  `sslFactory`, intercepteurs, `INIT`…) ; seules les URL PostgreSQL, MySQL et Oracle (et H2 en test).
- Création concurrente d'un même nom : 409 (et non 500).
