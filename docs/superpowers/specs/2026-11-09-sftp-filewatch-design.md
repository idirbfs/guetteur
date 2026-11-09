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

- `dispatch` : `start(run)`, validation synchrone sans entrée-sortie, remise à zéro de l'état, premier contrôle immédiat.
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

(complétées au fil de l'implémentation)
