# Jobs SFTP et FILE_WATCH — conception

Date : 2026-11-09. Statut : implémenté sur `feat/sftp-filewatch` (partie de `feat/connexions`). Suite du chantier
« Connexions, SQL_SCRIPT et SSH » (`2026-11-09-connexions-sql-ssh-design.md`, surtout l'addendum §8) : même modèle de
sécurité, mêmes connexions SSH, mêmes exécuteurs bâtis sur `ExecutorSupport`.

## 1. Intention

Un ordonnanceur « style VTOM » doit déplacer des fichiers entre machines (SFTP) et **attendre** qu'un fichier
apparaisse ou disparaisse avant de lancer la suite d'une chaîne (FILE_WATCH). Les deux types réutilisent les
connexions `SSH` existantes (empreinte d'hôte obligatoire, secret cloisonné par application) : aucun nouveau
`ConnexionType`.

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs :
- `SFTP` : `UPLOAD`, `DOWNLOAD`, `DELETE`, `LIST`, `MKDIR` vers une machine distante, avec délai global, abort réel,
  écrasement explicite, taille maximale, sortie lisible et bornée.
- `FILE_WATCH` : attendre l'apparition (`APPEARS`) ou la disparition (`DISAPPEARS`) d'un fichier (ou d'un motif glob),
  en local (racine confinée) ou sur une machine SSH/SFTP, avec stabilité de taille. **Aucun thread worker n'est bloqué
  pendant l'attente** : le mécanisme `RunExecutor.poll(Run)` (tick de `scheduler.tick-ms`) en est la base, comme pour
  `K8S_JOB`.
- Reprise après redémarrage : l'état de l'attente se reconstruit depuis le run (`started_at`, `output_ref`).
- Un drapeau par type (`scheduler.sftp.enabled`, `scheduler.filewatch.enabled`, défaut `false`).

Non-objectifs : transferts récursifs de répertoires, reprise d'un transfert interrompu, rebond/tunnel SSH, jokers dans
les chemins distants de `UPLOAD`/`DOWNLOAD`, surveillance par événements du système de fichiers (inotify), contrôle plus
fréquent que le tick, test de connexion propre à SFTP.

Anti-objectifs (échec même si « ça marche ») : une valeur de secret dans la base, l'audit, une réponse d'API, un log ou la
sortie d'un run ; un accès au système de fichiers du pod hors de la racine confinée (`..`, chemin absolu extérieur,
lien symbolique sortant) ; une commande shell construite par concaténation ; une clé d'hôte acceptée à l'aveugle ; un
thread worker occupé des heures par une attente.

## 3. Conception

### 3.1 Configuration

| Propriété | Défaut | Rôle |
|---|---|---|
| `scheduler.sftp.enabled` | `false` | active `SftpExecutor` |
| `scheduler.sftp.local-root` | vide | racine locale confinée ; **vide = type SFTP refusé** (le run échoue) |
| `scheduler.sftp.max-file-bytes` | 1 Gio | plafond de taille d'un transfert (le payload peut le réduire, pas le dépasser) |
| `scheduler.sftp.max-entries` | 1000 | plafond du nombre d'entrées d'un `LIST` |
| `scheduler.filewatch.enabled` | `false` | active `FileWatchExecutor` |
| `scheduler.filewatch.local-root` | vide | racine locale de FILE_WATCH ; vide = reprend `scheduler.sftp.local-root` ; les deux vides = surveillance locale refusée (la surveillance distante reste possible) |
| `scheduler.filewatch.check-timeout-seconds` | 30 | durée maximale d'**un contrôle** distant (connexion comprise) |

### 3.2 Chemins

- **Locaux** (classe `CheminsLocaux`) : relatifs à la racine, ou absolus **sous** la racine. Refus : vide, caractère NUL,
  segment `..`, absolu hors racine, lien symbolique dont la cible sort de la racine (y compris via un répertoire
  intermédiaire), lien symbolique non résolu. Un lien symbolique qui reste dans la racine est accepté.
- **Distants** : chaînes littérales passées au protocole SFTP, jamais à un shell. Seuls les caractères de contrôle sont
  refusés.
- **Variables** : `{{NOM}}` est rendu (`TemplateRenderer`) dans les seuls champs `local`, `remote`, `path` et `pattern`,
  après lecture du JSON ; la validation de confinement a lieu **après** le rendu. Variable inconnue : échec du run
  (code 400).

### 3.3 SFTP (`SftpExecutor`)

Payload : `{"connexion":"srv","operation":"UPLOAD|DOWNLOAD|DELETE|LIST|MKDIR","local":"…","remote":"…",
"overwrite":false,"maxBytes":N,"maxEntries":N,"pattern":"*.csv","parents":false,"ignoreMissing":false}`.

- `UPLOAD` (`local`, `remote`) : écrit dans `remote + ".part"` puis renomme ; refuse d'écraser sauf `overwrite`.
- `DOWNLOAD` (`remote`, `local`) : écrit dans un fichier temporaire du répertoire de destination puis le déplace ;
  les répertoires locaux manquants (sous la racine) sont créés ; refuse d'écraser sauf `overwrite`.
- `DELETE` (`remote`) : supprime un fichier ; `ignoreMissing` rend l'absence non fatale.
- `LIST` (`remote` = répertoire, `pattern` glob facultatif) : `type taille date nom`, trié par nom, au plus `maxEntries`.
- `MKDIR` (`remote`) : `parents` crée aussi les parents et tolère un répertoire existant.
- Délai global = `timeoutSeconds` (connexion, authentification et transfert) ; abort et délai ferment la session
  (même mécanisme que `SshExecutor`), le fichier partiel est supprimé.
- Code de sortie 0 = succès ; délai dépassé = 124.

### 3.4 FILE_WATCH (`FileWatchExecutor`)

Payload : `{"connexion":"srv"(facultatif),"path":"…","pattern":"*.csv"(facultatif),"mode":"APPEARS|DISAPPEARS",
"stableSeconds":N}`. Sans `connexion` : surveillance locale sous la racine confinée.
Sans `pattern`, `path` désigne le fichier ; avec `pattern`, `path` est un répertoire et le glob porte sur les noms.

- `dispatch` : `start(run)`, remise à zéro de l'état (nouvelle tentative), puis premier contrôle immédiat soumis au pool ;
  la validation du payload se fait dans le contrôle (payload invalide : échec immédiat du run).
- `poll` (tick, **sans entrée-sortie réseau**) : délai dépassé (`started_at + timeoutSeconds`) → échec « fichier non
  apparu avant le délai » (ou « toujours présent » en `DISAPPEARS`) ; sinon soumet **un** contrôle au pool de workers
  (jamais deux en parallèle pour un même run) et rend la main.
- Contrôle : observe le fichier (local, ou SSH/SFTP avec session ouverte puis fermée), applique `AttenteFichier` (fonction
  pure), puis écrit l'état par un `UPDATE` ciblé conditionné à `status = 'RUNNING'`.
- `APPEARS` : succès quand au moins un fichier correspond **et** que l'ensemble (noms + tailles) est inchangé depuis
  `stableSeconds` secondes (0 = dès la première observation). `DISAPPEARS` : succès quand l'observation positive est
  « aucun fichier ». Une erreur de contrôle n'est **jamais** une conclusion.
- État reconstructible : `run.output_ref` = `file-watch:{"sig":"<empreinte>","depuis":<epoch ms>}` ; le délai vient de
  `started_at`. Un redémarrage de l'ordonnanceur n'en perd rien : le tick suivant relit l'état et reprend.
- Erreurs : **permanentes** (connexion absente ou invalide, secret hors application ou introuvable, empreinte d'hôte
  inattendue, authentification refusée, chemin hors racine) → échec immédiat ; **transitoires** (réseau, serveur
  indisponible) → tolérées jusqu'au délai, la dernière est reportée dans `details` et dans le message final.
- Réconciliation des orphelins (`RunScheduler.reconcileOrphans`) : la règle générique (âge > max(15 min, délai + 5 min))
  reste un filet de sécurité ; elle n'est jamais atteinte par une attente vivante, qui échoue à son délai. `SFTP` est une
  exécution en mémoire comme `SSH` : perdue au redémarrage, réconciliée par la règle générique.

## 4. Sécurité (rappel des invariants)

Secrets masqués par `ExecutorSupport.ajouterSecrets` avant toute connexion ; connexion citée prise dans l'application du
job (`ConnexionService.resoudre`) puis `verifierPourUsage` (options saines, secret propre à l'application) ; empreinte
d'hôte obligatoire ; transitions d'état uniquement par `ExecutorSupport`. La garde de suppression d'une connexion
(`ConnexionService.jobsReferencant`) couvre aussi les jobs `SFTP` et `FILE_WATCH`.

## 5. Tests

Unitaires : `CheminsLocaux`, `AttenteFichier`. Intégration : serveur MINA SSHD embarqué avec `SftpSubsystemFactory` sur un
répertoire temporaire (SFTP, FILE_WATCH distant), H2 en mémoire, horloge contrôlée pour la stabilité et le délai.

## 6. Décisions de l'implémenteur

- **Racine vide = type SFTP refusé en entier** (y compris `LIST`/`DELETE`/`MKDIR` qui ne touchent pas le disque local) :
  lecture littérale de la consigne, une seule règle simple. Pour FILE_WATCH, la surveillance locale est refusée mais la
  surveillance distante reste possible (elle n'accède pas au disque du pod).
- **Racine propre à FILE_WATCH** (`scheduler.filewatch.local-root`, repli sur celle de SFTP) : un déploiement qui n'active
  que FILE_WATCH n'a pas à configurer une propriété `sftp`.
- **Pas de nouveau `ConnexionType`, pas de migration** : `SFTP` et `FILE_WATCH` tiennent dans `job.type varchar(16)`
  (`FILE_WATCH` = 10 caractères). La garde de suppression d'une connexion (`ConnexionService.jobsReferencant`) couvre ces
  types ; le test de connexion (`ConnexionTester`) est inchangé : il exige `scheduler.ssh.enabled` (documenté au runbook).
- **`AccesSsh` extrait de `SshExecutor`** (mêmes comportements, mêmes messages) pour ne pas dupliquer la vérification
  d'empreinte et l'authentification ; il ajoute la distinction `RefusPermanent` (empreinte, authentification) / transitoire,
  utile à FILE_WATCH, et annonce la session avant l'authentification (un abort la ferme aussitôt).
- **Payload strict** : champs inconnus refusés (`overwite` ne doit pas être ignoré en silence) ; rendu des variables
  champ par champ après lecture du JSON, jamais sur l'ensemble du payload (`operation`, `connexion`, `mode` ne sont pas
  rendus) ; un sentinelle évite que `TemplateRenderer` prenne un chemin commençant par `[` pour du JSON.
- **Upload par `.part` + renommage, téléchargement par fichier temporaire + déplacement** : un consommateur (ou un
  FILE_WATCH de l'autre côté) ne voit jamais un fichier à moitié écrit. Écrasement : renommage avec écrasement (protocole
  v5+, testé), sinon suppression puis renommage (v3, testé, non atomique).
- **Abort silencieux** : après `abort`, le thread de SFTP/FILE_WATCH ne rapporte rien (ni échec ni relance) : le run est
  `ABORTED` par l'opérateur ; un rapport concurrent pourrait déclencher une relance avant que l'opérateur n'ait commité.
  Un échec ou un succès rapporté par un contrôle FILE_WATCH est ignoré si le run n'est plus `RUNNING` (forcé, annulé).
- **Délai global SFTP** : minuterie qui ferme la session à l'échéance (le transfert bloqué en lecture se débloque), plus
  des délais restants sur la connexion et l'authentification ; code 124 comme SSH.
- **Précision de FILE_WATCH = tick** : pas de sommeil dans un worker pour affiner `stableSeconds` ; la stabilité se
  constate sur deux contrôles espacés d'au moins un tick quand `stableSeconds` est inférieur au tick.
- **Stabilité par taille seulement** (empreinte de l'ensemble noms+tailles), pas par date de modification : indépendant de
  l'horloge des machines. Un fichier qui disparaît puis réapparaît repart de zéro.
- **Liens symboliques jamais pris pour des fichiers surveillés** (local) ; `LIST` distant les signale par `l`.
- **État vide non persisté** (`output_ref` nul) ; l'état persisté contient la dernière erreur de contrôle **déjà masquée** ;
  les secrets de connexion ne restent pas en mémoire entre deux contrôles (`ExecutorSupport.oublierSecrets`).
- **Réconciliation des orphelins** : règle générique conservée (filet à délai + 5 min) ; seul le message change pour
  FILE_WATCH. `SFTP` est réconcilié comme `SSH`.
- **`ChainDesignValidator`** : le message de type obligatoire est construit depuis `JobType.values()` (plus de liste à
  tenir à jour à chaque nouveau type).

## 7. Limites connues

Pas de transfert récursif ni de reprise ; `overwrite` non atomique sur un serveur SFTP v3 ; l'abort ne tue pas une
opération déjà acceptée par le serveur ; `MAX_LECTURE_REPERTOIRE` (200 000 entrées) borne `LIST` et FILE_WATCH avec motif ;
une fuite de secret par encodage (le serveur renvoie le secret réencodé dans un nom de fichier) n'est pas masquée (limite
générale d'`ExecutorSupport.redact`).
