# Runbook valeur — APP0000 Ordonnanceur

## Dashboard Grafana
- URL : Grafana → dashboard **"APP0000 — Ordonnanceur"** (uid `ordonnanceur-app0000`)
  ou `/d/ordonnanceur-app0000`.
- Provisionné par le ConfigMap `monitoring/app0000-ordonnanceur-dashboard`
  (label `grafana_dashboard=1`, sidecar `grafana-sc-dashboard`).
- Panneaux : âge du dernier tick (jauge, seuils 45/95 s), runs 24 h,
  productions KO 24 h, runs abortés opérateur 7 j, séries KO/dispatch.

## Métriques exposées (`/actuator/prometheus`)
| Métrique | Sens |
|---|---|
| `scheduler_last_tick_seconds_ago` | âge du dernier tick moteur ; > 35 s pendant 2 ticks = incident |
| `scheduler_runs_dispatched_total` | runs démarrés (cumul) |
| `scheduler_runs_aborted_total` | runs tués par opérateur |
| `scheduler_productions_ko_total` | productions terminées DONE_KO |

## Alertes (PrometheusRule `monitoring/app0000-scheduler`)
1. **SchedulerHeartbeatLost** (critical) — `scheduler_last_tick_seconds_ago > 95` pendant 3 m
   - Vérifs : pod `app0000/app` en CrashLoop ? Postgres joignable ? `kubectl logs -n app0000 deploy/app`
   - Action : redémarrer le pod ; le rattrapage des créneaux manqués suivra la politique du trigger.
2. **SchedulerProductionFailed** (warning) — `increase(scheduler_productions_ko_total[10m]) > 0`
   - Vérif : UI `Historique` (filtre chaîne + plage) puis ouvrir les runs KO avec la sortie.
   - Action : bouton **relancer** sur le run KO (retry) ou sur la production entière.

## Routage Alertmanager
Les deux alertes portent le label `application=app0000` : ajouter un receiver
Discord/Slack/mail ciblé par ce label dans les values `alertmanager.config`
du chart `monitoring-kube-prometheus` (pattern : `receivers → routes(match: application: app0000)`).

## Actions explosement opérateur (API + UI)
| Action | Endpoint |
|---|---|
| relancer un run | `POST /api/runs/{id}/rerun` |
| maintenir / libérer | `POST /api/runs/{id}/hold` · `release` |
| arrêter un run (kill réel) | `POST /api/runs/{id}/abort` |
| relancer / arrêter une production | `POST /api/productions/{id}/rerun` · `abort` |
| lancement manuel | `POST /api/triggers/{id}/fire` |

Header optionnel `X-Operator: <nom>` pour la traçabilité (audit).

## Connexions (SQL_SCRIPT, SSH, EMAIL) et secrets

Une **connexion** (`/api/v1/connexions`) décrit une base JDBC ou une machine SSH d'une application. Elle ne
contient **jamais** de mot de passe : seulement `secretRef`, la référence de l'endroit où le lire. Les jobs la
désignent par son nom dans leur `taskPayload` : `{"connexion":"prod-db","sql":"…"}` (SQL_SCRIPT) ou
`{"connexion":"srv-batch","command":"…"}` (SSH) ou `{"connexion":"smtp","to":["…"],"subject":"…"}` (EMAIL).

Drapeaux (désactivés par défaut) : `scheduler.sql.enabled=true`, `scheduler.ssh.enabled=true`, `scheduler.email.enabled=true`. Désactivé, un
run du type échoue avec « Aucun exécuteur disponible pour le type … ».

Fournisseur de secrets : `scheduler.secrets.provider`.
- `env` (défaut, développement) : `secretRef` = nom d'une variable d'environnement du pod.
- `k8s` (production) : `secretRef` = `nomDuSecret/clé`, lu à chaque run dans le namespace
  `scheduler.k8s.namespace` ; exige `scheduler.k8s.enabled=true` et le `Role` `scheduler-secrets`
  (`k8s/rbac.yaml`, lecture seule). Un secret renouvelé est pris en compte au run suivant, sans redémarrage.

**Règle de nommage obligatoire** : le nom du secret (variable d'environnement, ou partie avant `/` d'un Secret
Kubernetes) doit commencer par le **code de l'application** suivi de `-` ou `_` (insensible à la casse). Une
connexion de l'application `FIN` ne peut référencer que `fin-…` / `FIN_…` : un opérateur ne peut pas lire le
secret d'une autre application. Contrôlé à la création, et refait à chaque run et test.

Créer un secret (commande à exécuter par l'exploitant, la valeur n'entre jamais dans le dépôt) :

```bash
kubectl create secret generic fin-db-prod -n app0000 --from-literal=pwd='<mot de passe>'
# connexion de l'application FIN : "secretRef": "fin-db-prod/pwd"
```

Les options ne doivent contenir aucun secret (champ `password`, `?password=`, `user:mdp@hôte` refusés) ni option de pilote
dangereuse (`allowLoadLocalInfile`, `autoDeserialize`, `socketFactory`, `sslFactory`, intercepteurs, `INIT`…) ; seules les
URL `jdbc:postgresql:`, `jdbc:mysql:` et `jdbc:oracle:` sont acceptées.

Options de connexion (JSON) : JDBC `{"url":"jdbc:postgresql://hôte:5432/base"}` (pilotes PostgreSQL, MySQL,
Oracle fournis) ; SSH `{"hostKeySha256":"SHA256:…","auth":"PASSWORD"|"KEY"}`. L'empreinte d'hôte est
obligatoire (`ssh-keygen -lf <(ssh-keyscan -t ed25519 hôte)`) ; en mode `KEY`, le secret est la clé privée PEM.
`POST /api/v1/connexions/{id}/test` vérifie l'accès sans lancer de job.

Limites connues : l'abort d'un job SSH coupe la liaison mais ne tue pas une commande déjà démarrée sur la machine distante ; pas de PL/SQL ni de procédures à délimiteur `/` ; une transaction par script (les DDL
MySQL/Oracle valident implicitement) ; pas de tunnel ni de rebond SSH.

## Jobs MESSAGE (publication sur Apache Kafka)

Un job `MESSAGE` publie un message sur un topic Kafka. Drapeau : `scheduler.message.enabled=true` (défaut
`false` ; désactivé, un run du type échoue avec « Aucun exécuteur disponible pour le type MESSAGE » et le test
d'une connexion répond « Type désactivé : scheduler.message.enabled »).

**Connexion KAFKA** (`/api/v1/connexions`, `type":"KAFKA"`). Serveur d'amorçage : `host`/`port` (9092 par
défaut) **ou** `options.bootstrapServers` (`"h1:9092,h2:9092"`), pas les deux. Options (JSON, liste blanche
stricte : tout autre champ est refusé en 400) :

| Champ | Rôle |
|---|---|
| `securityProtocol` (obligatoire) | `PLAINTEXT`, `SASL_PLAINTEXT`, `SASL_SSL` ou `SSL` |
| `saslMechanism` | `PLAIN`, `SCRAM-SHA-256` ou `SCRAM-SHA-512` (obligatoire avec `SASL_*`, interdit sinon) |
| `bootstrapServers` | liste `hôte:port,…` (10 au plus) à la place de `host`/`port` |
| `caPem` | certificat d'autorité en PEM (public) pour un broker dont le certificat n'est pas signé par une autorité du JVM ; `SSL`/`SASL_SSL` seulement |

Avec `SASL_*` : `username` et `secretRef` obligatoires (le secret est le mot de passe, lu par le
`SecretProvider`, nom préfixé par le code de l'application comme pour JDBC/SSH). Avec `PLAINTEXT`/`SSL` ils sont
refusés. La configuration JAAS est construite par l'ordonnanceur ; aucune propriété du client n'est modifiable.
TLS : vérification du nom d'hôte toujours active, magasin de confiance du JVM ou `caPem`.

Instance du homelab (dossier `kafka/`, chart Bitnami, un nœud KRaft) : listeners **PLAINTEXT**, donc
`{"securityProtocol":"PLAINTEXT"}` avec `host` = le service Kafka du namespace et `port` 9092, sans `username` ni
`secretRef`. Les messages circulent en clair : réseau de confiance seulement. Durcissement possible plus tard
(SASL/SCRAM, TLS) sans changer les jobs : seules les options de la connexion changent.

Payload du job : `{"connexion":"kafka-homelab","topic":"commandes","key":"{{DATE_PRODUCTION}}","value":{"date":"{{DATE_PRODUCTION}}"},"headers":{"source":"app0000"}}`.
- `value` : texte, ou objet/tableau JSON publié sérialisé. Pour une valeur JSON avec variables, écrire un
  **objet** (les variables y sont échappées correctement), pas un texte contenant du JSON.
- Topic : `[A-Za-z0-9._-]{1,249}`. Taille : clé + valeur + en-têtes ≤ 1 000 000 octets UTF-8.
- Délai : `timeoutSeconds` du job (3600 par défaut : le baisser, 30 à 60 s suffisent) ; abort pris en compte.
- Sortie du run : `topic=… partition=… offset=…`, jamais le contenu du message.
- **Secrets** : une variable secrète référencée dans le message, ou toute valeur d'un secret retrouvée dans la
  clé, la valeur ou les en-têtes, fait **échouer le run sans rien envoyer** (le masquage de la sortie ne
  protège pas le message publié).
- **Au moins une fois** : si l'acquittement se perd (délai, abort, réseau), le retry du moteur publie de nouveau.
  Les consommateurs doivent dédoublonner (clé fonctionnelle ou en-tête `{{DATE_PRODUCTION}}`).

`POST /api/v1/connexions/{id}/test` joint le cluster, lit ses métadonnées et liste les topics (10 premiers noms).

Limites connues : pas de TLS mutuel (certificat client), pas d'Avro ni de registre de schémas, pas de
message sans valeur (tombstone), pas de propriétés de client libres. Si le broker applique des ACL,
l'utilisateur SASL a besoin de `WRITE` sur le topic et de `IDEMPOTENT_WRITE` sur le cluster. SASL avec
`kafka-clients` 3.8 sur un JDK ≥ 23 est à revalider (l'image est en Java 21). RabbitMQ : hors périmètre, suite
possible (autre type de connexion et d'exécuteur).
### Courrier (job EMAIL, connexion SMTP)

Connexion de type `SMTP` : `host` (+ `port`, défaut 465 en `ssl`, 587 en `starttls`, sinon 25), `username` et `secretRef`
(mot de passe ; les deux ou aucun), options `{"starttls":true,"ssl":false,"from":"ordonnanceur@homelab.local"}`. Seules
ces trois clés sont admises. Un compte exige `ssl` ou `starttls` (jamais de mot de passe en clair) ; le certificat et le nom
d'hôte sont toujours validés. Pour un serveur à certificat d'autorité interne (mkcert…), monter le PEM de l'autorité et
poser `scheduler.email.ca-file=/chemin/ca.pem` : il s'ajoute aux autorités du JVM, il ne désactive aucune validation.
`POST /api/v1/connexions/{id}/test` se connecte, négocie le TLS et s'authentifie sans envoyer de courrier.

Payload du job : `{"connexion":"smtp","to":["a@x.fr"],"cc":[],"bcc":[],"subject":"Rapport {{DATE_PRODUCTION}}","body":"…","html":false}`
(`connexion`, `to` et `subject` obligatoires ; 50 destinataires, sujet 255 et corps 100 000 caractères au plus ; pas de
pièce jointe ; l'expéditeur vient de la connexion). `{{NOM}}` est rendu dans les adresses, le sujet et le corps ; en
`html:true` les valeurs sont échappées dans le corps.

À savoir :
- **Refus, pas masquage** : un courrier qui contient la valeur d'un secret (variable secrète, mot de passe de la
  connexion) n'est pas envoyé, le run échoue sans citer la valeur. Une variable ou une adresse contenant un saut de ligne
  est refusée.
- **Au moins une fois** : un envoi dont l'issue est incertaine (délai ou coupure entre le corps et la réponse du serveur)
  est un échec, donc rejoué par les retries du job : le destinataire peut recevoir le courrier deux fois. Mettre
  `retryCount` à 0 pour un courrier qui ne doit pas être doublé. Après un redémarrage, un run EMAIL perdu devient
  `DONE_KO` (réconciliation) et n'est pas rejoué : le courrier a pu partir.
- Un destinataire refusé par le serveur (`RCPT`) fait échouer l'envoi entier, personne ne reçoit le courrier.
- Succès = message accepté par le serveur (la sortie du run donne sa réponse, ex. l'identifiant de file) ; la remise
  finale au destinataire n'est pas suivie.
- L'abort ferme la connexion ; un courrier dont le corps est déjà parti peut être livré malgré tout. En TLS implicite
  (`ssl`), l'abort pendant la phase de connexion TCP n'agit qu'à la fin de celle-ci (bornée par le délai du job).
### Transferts de fichiers (SFTP) et attente de fichier (FILE_WATCH)

Les deux types réutilisent les connexions **SSH** ci-dessus (empreinte d'hôte obligatoire, secret préfixé par le code de
l'application) : aucune nouvelle sorte de connexion. Drapeaux (désactivés par défaut) : `scheduler.sftp.enabled=true`,
`scheduler.filewatch.enabled=true` ; désactivés, un run du type échoue avec « Aucun exécuteur disponible pour le type … ».
Le bouton « test » d'une connexion SSH exige `scheduler.ssh.enabled=true`, même si seuls SFTP ou FILE_WATCH sont activés.

**Racine locale confinée** (obligatoire pour tout accès au système de fichiers du pod) :
`scheduler.sftp.local-root=/data/transferts` (un volume dédié à l'ordonnanceur, sans écriture par des tiers).
`scheduler.filewatch.local-root` la remplace pour la surveillance locale ; les deux vides : SFTP est refusé (le run échoue
avec « aucune racine configurée ») et la surveillance **locale** l'est aussi (la surveillance distante reste possible).
Refusés : `..`, chemin absolu hors de la racine, lien symbolique dont la cible sort de la racine. Les chemins distants sont
des chaînes littérales du protocole SFTP (aucun shell). Réglages : `scheduler.sftp.max-file-bytes` (1 Gio),
`scheduler.sftp.max-entries` (1000), `scheduler.filewatch.check-timeout-seconds` (30).

**SFTP** : `taskPayload` = `{"connexion":"srv","operation":"UPLOAD|DOWNLOAD|DELETE|LIST|MKDIR","local":"sortie/x.csv",
"remote":"/in/x.csv","overwrite":false,"maxBytes":N,"maxEntries":N,"pattern":"*.csv","parents":false,"ignoreMissing":false}`.
`local` est relatif à la racine ; `{{NOM}}` (ex. `{{DATE_PRODUCTION}}`) est rendu dans `local`, `remote` et `pattern`
uniquement ; un champ inconnu (faute de frappe) fait échouer le run. L'upload écrit `remote.part` puis renomme (pas de
fichier partiel visible côté distant) ; le téléchargement passe par un fichier temporaire local. Écraser exige
`"overwrite":true`. Délai global = `timeoutSeconds` (code 124) ; l'abort coupe la session.

**FILE_WATCH** : `{"connexion":"srv"(facultatif),"path":"/in/x.csv","pattern":"*.csv"(facultatif),"mode":"APPEARS|DISAPPEARS",
"stableSeconds":30}`. Sans `connexion`, surveillance locale. Avec `pattern`, `path` est un répertoire. `APPEARS` conclut
quand un fichier correspond et que l'ensemble (noms, tailles) est inchangé depuis `stableSeconds` ; `DISAPPEARS` quand plus
rien ne correspond. L'attente n'occupe **aucun thread** : le tick (`scheduler.tick-ms`, 30 s) fait un contrôle par run
(donc la précision est celle du tick) ; le run reste `RUNNING`, ses détails disent ce qui est attendu ou la dernière erreur
de contrôle. Délai = `timeoutSeconds` du job, échec « fichier non apparu avant le délai » (code 124, relances du job
comprises). Un redémarrage de l'ordonnanceur ne perd rien : l'état est dans le run (`output_ref`), le tick suivant reprend.
Erreurs de configuration (connexion, secret, empreinte inattendue, authentification refusée, chemin interdit) : échec
immédiat ; erreurs réseau : tolérées jusqu'au délai. Si le poll ne conclut plus (type désactivé après coup), la
réconciliation des orphelins échoue le run au-delà de délai + 5 min.

Limites connues : pas de transfert récursif ni de reprise d'un transfert interrompu ; sur un serveur SFTP v3 (OpenSSH),
`overwrite` supprime la cible puis renomme (non atomique) ; l'abort ne tue pas une opération déjà acceptée par le serveur ;
les liens symboliques locaux ne correspondent jamais à un fichier surveillé ; un contrôle distant plus long que
`check-timeout-seconds` est abandonné (erreur tolérée, nouvel essai au tick suivant).
