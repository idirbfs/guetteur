# Client NRPE interne

`Executant` exécute lui-même les appels `check_nrpe` dont les options sont connues (`-H -p -c -a -t -n -u -2`), par une
connexion TCP depuis Java (`ClientNrpe`, `PaquetNrpe`, `OptionsCheckNrpe`), au lieu de lancer le binaire. Toute autre
option (`-3`, `-C`, `-4`, `-6`…) lance le binaire, qui garde son comportement. Réglage : `guetteur.execution.nrpe-interne`
(vrai par défaut ; faux = toujours le binaire). Le binaire n'est plus nécessaire dans l'image pour les cas courants.

## Ordre de démarrage : TLS anonyme

Le JDK lit `jdk.tls.disabledAlgorithms` **une seule fois**, au premier usage de TLS du processus. Si « anon » y figure encore à ce moment, aucun contrôle NRPE
ne passe (« No appropriate protocol (protocol is disabled or cipher suites are inappropriate) »). `GuetteurApplication.main` retire « anon » **en premier**
(`preparerTls`), avant Spring. Mesuré : un `HttpClient` suffit à tout casser ; Kafka et Lettuce non ; le pilote PostgreSQL le fait dès qu'il parle à un
serveur qui accepte TLS (Patroni/Spilo), alors qu'il ne le faisait pas face au `postgres:alpine` sans TLS. Symptôme : tous les contrôles NRPE en CRITICAL
avec ce message, redémarrages de pods compris.

## Protocole

- Paquet v2 : **1036 octets** dans chaque sens (2 version, 2 type, 4 CRC32, 2 code, 1024 texte, 2 alignement). Le CRC32
  couvre le paquet entier, champ CRC à zéro. Le texte de la commande est « commande!arg1!arg2 », 1023 octets au plus.
- Chiffrement : TLS 1.2 **anonyme** (ADH, `TLS_DH_anon_*`), comme `check_nrpe` : l'agent n'est pas authentifié. Le JDK
  désactive ces suites ; `ClientNrpe` retire `anon` de `jdk.tls.disabledAlgorithms` au chargement. Seule une socket qui
  active ces suites par son code les négocie ; elles ne sont pas dans les suites activées par défaut. La propriété est
  lue une fois par le JDK : si un autre usage de TLS (Redis `rediss://`, JDBC SSL) a initialisé JSSE avant le premier
  contrôle NRPE, la poignée de main échoue (« no cipher suites in common »).
- Erreurs, comme `check_nrpe` : connexion refusée et délai dépassé donnent CRITICAL (UNKNOWN pour le délai avec `-u`).

## Mesure (2026-12-11, démon NRPE 4.1.0 local, check_users, 32 appels en parallèle)

| | Binaire `check_nrpe` | Client interne |
|---|---|---|
| Débit (12 000 appels) | 416 / s | 501 / s |
| CPU du client par appel, user + système | 11,8 ms | 4,3 ms (marginal, sur 24 000 appels de plus) |
| CPU système, 12 000 appels | 46,6 s | 4,9 s |

Le débit est borné par le démon (il lance un plugin par connexion). Sur le mélange à 100 000 contrôles par minute
(27 300 appels NRPE par minute, 455 par seconde), cela fait environ 5,4 cœurs côté client avec le binaire contre 2 avec le
client interne. Estimation à partir de la mesure par appel, non remesurée à 100 000 par minute.

## Limites

- **Asynchrone** : `Ordonnanceur` n'a plus `paralleles` fils de plateforme bloqués. Un fil `ordonnanceur` prend les
  échéances et lance chaque contrôle dans un **fil virtuel** (`controle-N`). Un appel NRPE interne attend sa socket sans
  retenir de fil de plateforme ; il est borné par `guetteur.execution.paralleles-reseau` (5000 par défaut). Les contrôles qui
  lancent un processus restent bornés par `guetteur.execution.paralleles` (200) : chacun coûte un fork. Le retard mesuré compte l'attente d'une place. Les zones (workers) étaient déjà asynchrones.
- **Vieux agents non essayés** : seuls TLS 1.2 et un démon 4.1.0 ont été testés. Un agent qui ne parle que SSLv3/TLS 1.0
  avec des paramètres Diffie-Hellman de 512 bits demanderait de réactiver ces protocoles et ces tailles de clé dans le JDK.
  À vérifier sur les agents du Shinken avant la bascule.
- Paquets v3 (sorties de plus de 1023 octets) non gérés : l'option `-3` lance le binaire.
- Sortie de l'agent limitée à 1023 octets (v2).

## Tests

`mvn test` : `PaquetNrpeTest`, `OptionsCheckNrpeTest`, `ClientNrpeTest` (faux démon en clair et en ADH), `ExecutantNrpeTest`,
`OrdonnanceurAsynchroneTest` (8 appels NRPE en vol avec 2 « paralleles » ; processus toujours limités à `paralleles`).
Contre un vrai démon : `mvn test -Dtest.nrpe=127.0.0.1:5666` (commande `check_users`).

## Plugins lancés en processus : exécution asynchrone

`Executant.executerAsync` rend un `CompletableFuture` ; `executer` l'attend pour les appelants synchrones (worker, notifications).
Plus aucun fil ne lit ni n'attend un processus : la sortie va dans un fichier temporaire (`guetteur-sortie-<pid>-<n>` dans
`java.io.tmpdir`, mode 600, supprimé à la fin), `Process.onExit()` signale la fin et `orTimeout` porte le délai. Le groupe de
processus est tué à la fin (appel `kill(2)` par l'API FFM, `Enable-Native-Access` dans le manifeste du jar ; repli sur
`/bin/kill`), comme avant. Annuler le futur tue le processus : l'arrêt de l'ordonnanceur annule les contrôles en cours.

- Reste un fil de plateforme par processus en cours : le « process reaper » du JDK, hors de notre contrôle.
- Un plugin qui écrit sans fin remplit le fichier jusqu'au délai (10 s) ; seuls les 8 192 premiers octets sont relus. Avec un
  tube, le plugin aurait été vidé sans rien stocker. Les plugins autorisés sont ceux des répertoires de confiance.
- Mesure (6 000 `check_dummy`, 32 en parallèle) : environ 9 % de débit et 12 % de CPU en plus qu'avec les fils de lecture
  (2 700 contre 2 970 processus/s) : fichier, `kill` et passages entre fils virtuels. Le gain est la disparition des fils de
  lecture, pas le débit de fork.
