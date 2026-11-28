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
| `scheduler_agents{etat}` | agents d'exécution par état (toutes les valeurs, zéros compris) |
| `scheduler_agent_runs_en_cours{agent}` | runs RUNNING par agent |

## Alertes (PrometheusRule `monitoring/app0000-scheduler`)
1. **SchedulerHeartbeatLost** (critical) — `scheduler_last_tick_seconds_ago > 95` pendant 3 m
   - Vérifs : pod `app0000/app` en CrashLoop ? Postgres joignable ? `kubectl logs -n app0000 deploy/app`
   - Action : redémarrer le pod ; le rattrapage des créneaux manqués suivra la politique du trigger.
2. **SchedulerProductionFailed** (warning) — `increase(scheduler_productions_ko_total[10m]) > 0`
   - Vérif : UI `Historique` (filtre chaîne + plage) puis ouvrir les runs KO avec la sortie.
   - Action : bouton **relancer** sur le run KO (retry) ou sur la production entière.
3. **AgentHorsLigne** (warning) — `scheduler_agents{etat="HORS_LIGNE"} > 0` pendant 5 m
   - Voir la section « Agents d'exécution distants » ci-dessous.

## Routage Alertmanager
Les deux alertes portent le label `application=app0000` : ajouter un receiver
Discord/Slack/mail ciblé par ce label dans les values `alertmanager.config`
du chart `monitoring-kube-prometheus` (pattern : `receivers → routes(match: application: app0000)`).

## Actions explosement opérateur (API + UI)
| Action | Endpoint |
|---|---|
| relancer un run | `POST /api/v1/runs/{id}/rerun` |
| maintenir / libérer | `POST /api/v1/runs/{id}/hold` · `release` |
| arrêter un run (kill réel) | `POST /api/v1/runs/{id}/abort` |
| relancer / arrêter une production | `POST /api/v1/productions/{id}/rerun` · `abort` |
| lancement manuel | `POST /api/v1/triggers/{id}/fire` |
| sauter une étape (WAITING/PENDING/HELD) : comptée comme terminée OK pour la suite | `POST /api/v1/runs/{id}/skip` |
| prévoir / lister / annuler le saut d'une étape pour une date de production à venir | `POST` · `GET /api/v1/chain-steps/{id}/planned-skips`, `DELETE .../{date}` |
| simulation « et si férié / ouvert » du planning (lecture seule) | `GET /api/v1/planning/simulation?jours=14&ferie=AAAA-MM-JJ&ouvert=AAAA-MM-JJ` |

Header optionnel `X-Operator: <nom>` pour la traçabilité (audit).

## Ressources (mutex / quotas) et priorités

Un job peut consommer des ressources de son environnement : **mutex** (un seul run à la fois) ou **quota** (N runs). Un run ne
passe `PENDING → RUNNING` que s'il obtient tous ses jetons (tout ou rien) ; sinon il reste `PENDING` et son motif est visible
(« en attente de la ressource X (u/c utilisés, n demandés) ») dans l'exploitation et sur `GET /ressources/{id}`
(détenteurs et runs en attente).
- **Voir l'occupation** : page « Ressources » de l'interface, ou `GET /api/v1/ressources?environmentId=`. Métriques :
  `scheduler_ressource_jetons_utilises{ressource,environnement}`, `scheduler_ressource_attente_runs`,
  `scheduler_ressource_refus_total{ressource}`, `scheduler_ressource_acquisitions_total`.
- **Libération** : à la fin du run (tout statut final) et au retour en `PENDING` pour une relance ; le moteur balaie aussi à chaque
  avancement les jetons des runs qui ne sont plus `PENDING`/`RUNNING` (abandon opérateur, crash). Un jeton d'un run `PENDING`
  plus vieux que le TTL de la ressource (`ttlSecondes`, 3600 s par défaut) est rendu (réservation périmée). Un jeton de run
  `RUNNING` n'expire jamais seul : un run bloqué doit être arrêté (abort) ou réconcilié, le jeton part alors.
- **Run bloqué en attente** : vérifier le détenteur (`GET /ressources/{id}`), puis l'arrêter ou le forcer. Réduire la capacité
  sous l'occupation est permis (les détenteurs gardent leurs jetons, les nouveaux attendent). Une ressource utilisée par un job ne
  peut pas être supprimée (409).
- **Priorités** : entier du job (-1000..1000, 0 par défaut, grand = prioritaire) ; en contention (ressources ou
  `scheduler.worker-threads`), les runs prêts partent par priorité puis ancienneté. Pas de préemption : un run lancé n'est jamais interrompu.
- **Deux répliques** : acquisition par verrou de ligne sur les ressources (ordre des ids), donc exacte entre répliques ; la libération par
  balayage est idempotente sur toute réplique. Un run `AGENT` n'est remis qu'une fois ses jetons acquis.
- Droit `RESSOURCE` (lecture/écriture) à l'échelle de l'environnement, à ajouter aux profils des exploitants.

## Connexions (SQL_SCRIPT, SSH, EMAIL) et secrets

Une **connexion** (`/api/v1/connexions`) décrit une base JDBC, une machine SSH, un serveur SMTP ou un cluster Kafka d'un **environnement** (nom unique dans l'environnement ; un job la résout dans l'environnement de son application). Elle ne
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
Kubernetes) doit commencer par le **code de l'environnement** de la connexion suivi de `-` ou `_` (insensible à la casse). Une
connexion de l'environnement `FIN` ne peut référencer que `fin-…` / `FIN_…` : un opérateur ne peut pas lire le
secret d'un autre environnement. Les connexions migrées par V42 gardent en plus, dans `prefixe_secret_herite`, l'ancien code
d'application (non exposé par l'API) : leurs secrets existants restent lisibles sans renommage ; les connexions créées ensuite
n'ont que le préfixe d'environnement. Contrôlé à la création, et refait à chaque run et test.

**Créer un secret de connexion** (commande à exécuter par l'exploitant, la valeur n'entre jamais dans le dépôt) :

```bash
kubectl create secret generic fin-db-prod -n app0000 --from-literal=pwd='<mot de passe>'
# connexion de l'environnement FIN : "secretRef": "fin-db-prod/pwd"
```

Puis, avec le provider `k8s` : **ajouter le nom du secret** (`fin-db-prod`) dans `resourceNames` du `Role` `scheduler-secrets`
(`k8s/rbac.yaml`), par une PR : le `Role` ne donne accès qu'aux secrets listés, pas aux autres Secrets du namespace
(`scheduler-db`, `app0000-tls`…), et ArgoCD rétablit la liste du dépôt (`selfHeal`). Ne jamais vider `resourceNames` (vide = tous
les Secrets). Avec le provider `env` (production actuelle), le Secret est injecté en variable d'environnement dans
`k8s/deployment.yaml` (`secretKeyRef`) et le `Role` n'est pas utilisé. Une référence `env` ne peut jamais désigner une variable de
l'ordonnanceur (préfixes `DB_`, `SPRING_`, `SCHEDULER_`, `KUBERNETES_`, `JAVA_`, `JDK_`, `AWS_`, `KEYCLOAK_`), même si le code
de l'environnement y ressemble.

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
`kafka-clients` 4.4 (Spring Boot 4.2) sur JDK 25 : le contournement du retrait du SecurityManager est livré dans Kafka 4.x, mais SASL reste à revalider contre un vrai broker. RabbitMQ : hors périmètre, suite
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
## Canal temps réel (WebSocket)

L'interface reçoit des **indices** (« ce run / cette production / cette chaîne a changé ») et relit alors en REST ;
elle ne fait plus de polling toutes les 5 s. Point d'entrée : `/api/v1/ws/events` et `/api/v1/ws/events` (WebSocket
texte). Conception : `docs/superpowers/specs/2026-11-09-temps-reel-design.md`.

Trames serveur : `HELLO` (à la connexion : le client relit tout), `RUN_UPDATED` / `PRODUCTION_UPDATED` /
`CHAIN_UPDATED` (`chainId`, `productionId`, `runId`, `status`, `ts`), `PONG`. Client : `{"action":"subscribe","chainIds":[1,2]}`
(remplace l'abonnement ; vide ou absent = toutes les chaînes lisibles), `{"action":"ping"}`. Aucune donnée métier
dans les trames. Sécurité activée : jeton OIDC en `?access_token=` (un navigateur ne peut pas poser d'en-tête),
validé comme pour le REST, événements de production filtrés par droit `PRODUCTION:READ` par application,
`AGENT_UPDATED` réservé à `GLOBAL:AGENT:READ`, session fermée (code 1008) à l'expiration du jeton et (code 4401,
« Droits modifiés ») seulement si les droits de cet utilisateur ont changé (au changement de version de sécurité, le
serveur recalcule les droits de chaque utilisateur connecté ; les autres sessions restent ouvertes) : le client se
reconnecte avec ses nouveaux droits. Si le WebSocket tombe, le client doit revenir à un polling lent : le canal est une optimisation, jamais la
seule source de vérité (un indice peut se perdre : file pleine, base indisponible).

### Configuration Nginx (front, `proxy_pass` vers l'API)

```nginx
# Dans le bloc http : l'en-tête Connection n'est « upgrade » que pour une ouverture WebSocket
map $http_upgrade $connection_upgrade { default upgrade; '' close; }

location ~ ^/api(/v1)?/ws/events$ {
    proxy_pass http://app:8080;
    proxy_http_version 1.1;                          # obligatoire (WebSocket)
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $connection_upgrade;
    proxy_set_header Host $host;
    proxy_read_timeout 3600s;                        # connexion longue (défaut 60 s : coupe un client silencieux)
    proxy_send_timeout 3600s;
    proxy_buffering off;
    access_log off;                                  # ou un log_format avec $uri : $request_uri contient le jeton
}
location /api/ { proxy_pass http://app:8080; ... }   # le reste de l'API est inchangé
```

Points à vérifier : le serveur envoie un Ping toutes les 25 s (`scheduler.realtime.heartbeat-ms`), donc même le
`proxy_read_timeout` par défaut de 60 s tient, mais 3600 s évite les coupures en cas de retard. **Ne pas journaliser
`$request_uri` ni `$request` pour cette route** (le jeton y figure). Derrière un ingress Kubernetes (ingress-nginx),
l'équivalent est l'annotation `nginx.ingress.kubernetes.io/proxy-read-timeout: "3600"` (et `proxy-send-timeout`) ;
les en-têtes `Upgrade`/`Connection` y sont gérés seuls. Si `Host` n'est pas transmis, la poignée de main peut être
refusée par le contrôle d'origine : par défaut toutes les origines sont acceptées
(`scheduler.realtime.allowed-origins=*`), restreindre avec des motifs (`https://app.homelab.local`) si besoin.
Journaux de l'application : jamais de DEBUG/TRACE sur `org.apache.coyote` ni TRACE sur `org.springframework.web`
(ils écrivent l'URL ou les en-têtes bruts, jeton compris).

### Deux répliques

Une seule réplique fait avancer les runs (lease du tick), mais un navigateur peut être connecté à l'autre : chaque
réplique écrit ses événements dans la table `realtime_event` (migration V12, purgée après 5 min) et lit ceux des
autres **seulement si elle a des clients connectés**. **Latence attendue** : navigateur sur la réplique qui a émis,
quelques dizaines de ms après le commit ; sur l'autre réplique, au plus `scheduler.realtime.outbox-poll-ms` (500 ms)
plus le traitement du lot, soit 0,5 à 1 s. Avec une seule réplique, `scheduler.realtime.outbox-enabled=false` supprime
toute écriture en base. Désactiver complètement le canal : `scheduler.realtime.enabled=false` (le point d'entrée
répond alors 404, rien n'est émis).

### Réglages (`scheduler.realtime.*`) et métriques

| Propriété | Défaut | Rôle |
|---|---|---|
| `max-sessions` | 500 | clients simultanés par réplique (au-delà : 503 à la poignée de main) |
| `session-queue-size` | 1024 | trames en attente par client ; pleine = client trop lent, déconnecté (il se reconnecte et relit) |
| `send-timeout-ms` | 5000 | délai maximal d'un envoi vers un client |
| `heartbeat-ms` | 25000 | Ping serveur ; client sans signe de vie depuis 3 intervalles = fermé |
| `publish-queue-size` | 10000 | file mémoire du publicateur ; pleine = événement perdu (compté) |
| `outbox-poll-ms` / `outbox-retention-ms` | 500 / 300000 | lecture et conservation de l'outbox |
| `allowed-origins` | `*` | origines acceptées à la poignée de main |

| Métrique (`/actuator/prometheus`) | Sens |
|---|---|
| `scheduler_realtime_clients_connected` | clients WebSocket connectés à cette réplique |
| `scheduler_realtime_events_emitted_total` | événements acceptés après commit |
| `scheduler_realtime_frames_sent_total` | trames déposées dans la file d'un client |
| `scheduler_realtime_events_lost_total{raison}` | pertes : `file`, `resolution`, `client_lent`, `envoi`, `outbox` |

Diagnostic : `client_lent` ou `envoi` qui montent = clients réseau lents ou coupés (normal en petite quantité) ;
`outbox` qui monte = base indisponible ou migration V12 absente (le canal local continue) ; `file` qui monte =
rafale supérieure à `publish-queue-size`.

## Agents d'exécution distants (jobs de type AGENT)

Un agent est un petit processus installé sur une machine distante : il se connecte en WebSocket au serveur
(`/api/v1/agents/connexion`, sortant uniquement, aucun port à ouvrir sur la machine) et exécute les scripts des jobs
`AGENT` qui le visent.

### Déclarer un agent
- UI : écran Agents, bouton de création ; ou API : `POST /api/v1/agents` avec `{"nom": "srv-compta", "description": "...", "runsMax": 10}`.
- Le **jeton** n'est affiché qu'à la création (réponse de `POST /api/v1/agents`) : le copier immédiatement, il n'est ni
  stocké en clair ni relisible (seule son empreinte SHA-256 est en base).
- Un job de type `AGENT` désigne ensuite l'agent (`agentId`) et son script (`taskPayload`).

### Installer l'agent
Voir le README du dépôt de l'agent, `spring-boot/APP0000-AGENT` (installation, fichier de configuration, service
systemd). Il faut y renseigner l'URL du serveur (`wss://app0000.homelab.local/api/v1/agents/connexion`) et le jeton.
Après démarrage, l'agent passe `EN_LIGNE` dans l'écran Agents (dernier contact mis à jour toutes les 10 s).

### Régénérer un jeton
`POST /api/v1/agents/{id}/jeton` (ou bouton de l'écran Agents). L'ancien jeton est refusé immédiatement (401) et la session
ouverte est fermée : mettre à jour le jeton dans la configuration de l'agent puis le redémarrer. Les runs en cours
continuent côté agent et seront repris à sa reconnexion.

### Connexion concurrente refusée (deux installations, un même jeton)
- Symptôme : la page Agents affiche un bandeau « connexion concurrente refusée » ; l'audit contient
  `AGENT_CONNEXION_CONCURRENTE_REFUSEE` (une entrée par minute au plus) ; côté agent, fermeture WebSocket code `4409`
  (« agent déjà connecté depuis <hôte> (instance <8 car.>) »), nouvelle tentative toutes les 5 minutes.
- Cause : chaque installation de l'agent a un identifiant d'instance (UUID dans son répertoire de données). Une instance
  différente est refusée tant que la session de l'autre est vivante (contact de moins de 30 s). Cause fréquente : une
  ancienne unité systemd (`app0000-agent.service`) encore active après l'installation du paquet `.deb`. Un agent 1.x
  (sans instance) ne bénéficie pas de cette protection : la dernière connexion gagne, tant que l'ancienne unité tourne.
- Action : sur la machine indiquée, `sudo systemctl disable --now app0000-agent.service`, puis vérifier que le bandeau
  disparaît (15 minutes après le dernier refus) et que l'agent reste `EN_LIGNE`. Si la session « vivante » est en
  réalité morte (kill -9, coupure réseau), l'autre instance est acceptée d'elle-même après 30 s sans contact.
- Le superviseur n'est pas concerné (il parle en HTTP, sans session WebSocket).

### TLS : secret `app0000-tls`
L'ingress déclare le secret `app0000-tls` (il n'est pas commité). Tant qu'il n'existe pas, l'ingress sert son certificat
par défaut et le HTTP reste utilisable (`ssl-redirect: "false"`). Création à partir de la CA mkcert :

```bash
mkcert -cert-file app0000.pem -key-file app0000-key.pem app0000.homelab.local
kubectl -n app0000 create secret tls app0000-tls --cert=app0000.pem --key=app0000-key.pem
```

La machine de l'agent doit faire confiance à la CA mkcert (`mkcert -CAROOT` pour retrouver `rootCA.pem`).
Les délais `proxy-read-timeout` / `proxy-send-timeout` de l'ingress (3600 s) laissent la connexion WebSocket ouverte ;
le ping serveur (20 s) et les battements agent (10 s) la maintiennent active.

### Agent hors ligne avec des runs en attente
- Supervision : métrique `scheduler_agents{etat}` (état `HORS_LIGNE` : plus de contact depuis 30 s), alerte Prometheus
  `AgentHorsLigne` (> 0 pendant 5 min) et notification webhook global après 2 min **si** l'agent a des runs `RUNNING` ou
  `PENDING` (une seule notification par coupure).
- Le serveur **attend indéfiniment** le retour de l'agent : ni le tick ni la reprise des orphelins ne touchent ses runs.
  À la reconnexion, l'agent déclare ses lancements en cours et renvoie les résultats mis de côté ; un `LANCER` sans
  `RECU` est renvoyé avec le même identifiant.
- Options de l'opérateur : (1) attendre le retour de l'agent (cas normal : redémarrage, coupure réseau) ;
  (2) « arrêter » le run (`POST /api/v1/runs/{id}/abort`) : le run passe `ABORTED` tout de suite et l'ordre `ARRETER` est
  transmis à l'agent dès qu'il se reconnecte ; (3) suspendre l'agent (`POST /api/v1/agents/{id}/suspendre`) pour ne plus lui
  remettre de nouveaux runs pendant une intervention.
- Relancer après un « arrêter » : le run étant `ABORTED` tout de suite, la relance est autorisée aussitôt, alors que
  l'ancien script peut encore être en train d'être tué (SIGTERM puis SIGKILL après 10 s, ou agent hors ligne qui n'a pas
  encore reçu l'ordre). Attendre la fin du script côté agent avant de relancer, sous peine de deux exécutions en parallèle.
- Avec `scheduler.agents.enabled=false`, les runs `AGENT` restent `PENDING` indéfiniment : ils ne sont ni remis ni mis en
  échec. Réactiver les agents (ou arrêter les runs) pour les débloquer.

## Sécurité : profils et droits

### Activer la sécurité
1. Keycloak (realm `infra`) : client public `app0000-ui` (code + PKCE), groupe `ordonnanceur` contenant les utilisateurs
   autorisés, mapper « Group Membership » vers le claim `groups` (sans chemin complet) sur le scope dédié du client seulement ; le back
   valide le claim `azp` (= `client-id`), pas d'audience à configurer. Tout cela est fait par `scripts/keycloak-ordonnanceur.sh`
   (`KC_ADMIN_USER`, `KC_ADMIN_PASSWORD`, `KC_CA`, `KC_RESOLVE` ; idempotent ; vérifie que les autres clients du realm
   ne changent pas ; affiche l'URL à mettre dans `console-utilisateurs-url`).
2. Back : `scheduler.security.enabled=true`, `scheduler.security.issuer-uri=https://keycloak.homelab.local/auth/realms/infra`
   (la JVM doit faire confiance à la CA mkcert), et `scheduler.security.admins-initiaux=<identifiant>[,<identifiant>]`.
   Autres réglages : `groupe-requis`, `groups-claim`, `client-id` (validation `azp`), `console-utilisateurs-url`.
3. Se connecter avec un compte listé dans `admins-initiaux` : il reçoit le profil `ADMIN` ; créer ensuite les profils et
   attribuer les droits dans l'écran Administration (`/api/v1/admin/*`). Sécurité activée avec `admins-initiaux` vide : l'application **refuse de démarrer**.
4. Retour arrière immédiat : `scheduler.security.enabled=false` (tout redevient ouvert, aucun écran de connexion).

### Prérequis dans le cluster (créés hors dépôt, avant de fusionner)
```bash
# CA mkcert : le pod de l'ordonnanceur en fait un magasin de confiance JVM (init-container `truststore`)
kubectl -n app0000 create configmap mkcert-ca --from-file=ca.crt="$(mkcert -CAROOT)/rootCA.pem"
# Certificat joker du homelab copié pour l'ingress de l'interface (HTTPS : requis par PKCE)
kubectl -n ingress-nginx get secret wildcard-homelab-local-tls -o json \
  | python3 -c 'import sys,json; s=json.load(sys.stdin); s["metadata"]={"name":"app0000-ui-tls","namespace":"app0000-ui"}; print(json.dumps(s))' \
  | kubectl apply -f -
# Le Secret `scheduler-db` (DB_USER, DB_PASSWORD) existe déjà dans le cluster : NE PAS le recréer, le mot de passe de
# PostgreSQL en dépend. Il n'est simplement plus versionné dans le dépôt (k8s/postgres.yaml). Comme Argo CD pourrait
# l'élaguer (prune) à la prochaine synchronisation, le protéger AVANT de synchroniser :
kubectl -n app0000 annotate secret scheduler-db argocd.argoproj.io/sync-options=Prune=false --overwrite
# (le mot de passe actuel est encore « change-me-prod » : à changer ensuite, en même temps dans PostgreSQL et dans le Secret)
```
Sans le ConfigMap `mkcert-ca` le pod ne démarre pas (volume manquant) ; sans le secret `app0000-ui-tls` l'ingress sert encore
en HTTP (`ssl-redirect: "false"`) mais la connexion OIDC échoue (contexte non sécurisé).

### Verrouillé dehors (plus aucun administrateur)
Ajouter l'identifiant du compte à `scheduler.security.admins-initiaux` et redémarrer : à la connexion suivante il
retrouve le profil `ADMIN`. Retirer la propriété ensuite si ce n'est plus voulu.

### Points de vigilance
- `GLOBAL:ADMINISTRATION:WRITE` équivaut à `ADMIN` : qui l'a peut s'attribuer le profil `ADMIN`. À accorder comme tel.
- L'identifiant d'un utilisateur vient du claim `preferred_username`. Pour que `admins-initiaux` reste sûr, cet
  attribut ne doit **pas** être modifiable par l'utilisateur dans Keycloak (sinon quiconque choisit le nom d'un
  administrateur initial devient administrateur).
- Les droits sont mis en cache par version de sécurité (`securite_version`, relue à chaque contrôle) : un changement est
  vu par les deux répliques immédiatement, et ferme au battement suivant les sessions temps réel des utilisateurs dont les droits ont changé.

## Durcissement des exécuteurs (SHELL, HTTP, droit de code)

### Jobs SHELL : environnement et répertoire de travail
Le shell n'hérite **pas** de l'environnement du pod (qui porte `DB_PASSWORD`, les Secrets injectés, `KUBERNETES_*`, les jetons).
Il reçoit : la liste blanche `scheduler.shell.variables-heritees` (défaut `PATH,LANG,LC_ALL,TZ` ; `PATH` a une valeur par défaut
s'il manque), `HOME` et `PWD` = répertoire de travail du run, puis les variables de l'application et de la chaîne
(`DATE_PRODUCTION`, `CHAINE`, `RUN_ID`, variables définies). Le répertoire de travail est un sous-répertoire propre au run sous
`scheduler.shell.work-dir` (défaut : répertoire temporaire de la JVM), supprimé à la fin ; ce n'est **pas une prison** : le
shell garde les droits de l'utilisateur du pod. Un script qui avait besoin d'une variable du pod doit la recevoir comme
variable d'application ou d'être ajoutée à `variables-heritees`. Le timeout du job (`timeoutSeconds`, 3600 s par défaut) tue le
shell et ses descendants (code 124).

### Jobs HTTP : filtre anti-SSRF (`scheduler.http.*`)
Refusés par défaut (échec du run, code 403, message « Destination refusée (…) ») : schémas autres que http/https, bouclage
(127/8, ::1, `localhost`), adresse nulle, link-local (169.254/16 dont `169.254.169.254`, fe80::/10), multicast, plages de services
Kubernetes (`scheduler.http.reseaux-refuses`, défaut `10.96.0.0/12,10.43.0.0/16,fc00::/7,0.0.0.0/8`) et noms internes
(`scheduler.http.suffixes-refuses`, défaut `.svc,.cluster.local,.internal,localhost`). Les réseaux privés ordinaires (192.168/16,
172.16/12, autres 10/8, dont l'ingress du homelab) restent joignables. Le nom est résolu **au moment de l'appel** et toutes les
adresses obtenues sont contrôlées (un nom qui pointe, même en partie, vers une adresse refusée est refusé ; la JVM met en cache
30 s les résolutions, ce qui limite le « DNS rebinding » sans l'éliminer pour un DNS à TTL nul). Les redirections ne sont plus
suivies automatiquement : chacune est revérifiée (5 au maximum, `scheduler.http.max-redirections`).

Exceptions : `scheduler.http.hotes-autorises` (variable `SCHEDULER_HTTP_HOTES_AUTORISES`, liste séparée par des virgules) :
motifs de noms (`*.monitoring.svc.cluster.local`, `vault.vault.svc.cluster.local`) ou réseaux CIDR (`10.43.0.0/16`,
`192.168.20.5`). `scheduler.http.mode-strict=true` : **seuls** les hôtes de cette liste sont joignables. Le manifeste
`k8s/deployment.yaml` autorise les services de vérification de santé du homelab (voir `docs/INFRA-HOMELAB.md`) : à compléter
si un job HTTP échoue en 403 sur un service interne légitime. Ne touche que le type HTTP (pas les webhooks d'alerte).

### Droit `JOB:EXECUTE_CODE`
Créer ou modifier (ou transformer en) un job **SHELL, SSH, SQL_SCRIPT, AGENT ou K8S_JOB** exige `JOB:EXECUTE_CODE` en plus de
`JOB:WRITE`, au catalogue de jobs (`POST/PUT /jobs`) comme dans la publication de conception (`PUT /chains/{id}/design`, y compris
publication d'une proposition et restauration d'une version : 403 « Droit manquant : <portée>:JOB:EXECUTE_CODE », rien n'est
écrit). Un job renvoyé tel quel (déplacement de boîtes) n'exige rien. HTTP, MESSAGE, EMAIL, SFTP, FILE_WATCH, SUB_CHAIN, GATE
et ERREUR_APPLICATION ne l'exigent pas. La migration V25 donne le droit au profil `ADMIN` (et aux profils à inclusion `TOUT`) ;
aucun autre profil, même avec `JOB:WRITE`, ne l'a : pour l'attribuer, Administration > Profils > cocher « Écriture de code
exécutable » sur la portée voulue (environnement, application), ou le code `<portée>:JOB:EXECUTE_CODE` par l'API
`PUT /admin/profils/{id}/droits` (champ `droits`). Sécurité désactivée : aucun contrôle (inchangé).

**Secrets** : `JOB:WRITE` ne permet pas de lire une valeur de secret (variables secrètes renvoyées en `***`, `secretRef` = simple
référence, jamais de valeur dans l'audit ni les logs). Un job de code, lui, peut lire les variables de son application : c'est
pourquoi son écriture est réservée par `JOB:EXECUTE_CODE`.

## Déploiement : migrations longues et sondes de démarrage

**Incident V21** : la migration Flyway V21 a pris 2 min 15 en production. Avec l'ancienne sonde de vivacité (`initialDelaySeconds: 60`, 3 échecs × 30 s = 150 s), Kubernetes tuait le pod avant la fin de la migration, qui repartait de zéro : boucle de redémarrage.

**Correction** (`k8s/deployment.yaml`) : un `startupProbe` (`/actuator/health`, toutes les 10 s, 60 échecs tolérés = **10 minutes**) suspend liveness et readiness tant que l'application n'a pas démarré. Une fois le démarrage réussi, `livenessProbe` (30 s) et `readinessProbe` (10 s) prennent le relais sans délai initial. Si une migration doit dépasser 10 minutes, augmenter `failureThreshold` avant de déployer.

**Avant un déploiement qui contient une migration** :
1. Sauvegarde : `kubectl -n app0000 exec postgres-0 -- pg_dump -U scheduler -Fc scheduler > scheduler-$(date +%F).dump` (à conserver hors du pod) ; test de restauration périodique.
2. Essai à volume réaliste : jouer la migration sur une copie de la base de production (restaurer le dump dans un Postgres jetable) et chronométrer. Un test sur H2 ou sur une base vide ne dit rien du temps réel (index, réécriture de table, volumétrie des tables `run` et `audit_log`).
3. Prévoir le temps mesuré avec marge dans le `failureThreshold` du `startupProbe`.
4. Pendant le déploiement : `kubectl -n app0000 logs -f deploy/app` (progression Flyway) ; une seule réplique doit migrer (le `RollingUpdate` ne démarre pas la seconde avant que la première soit prête).
5. Retour arrière : une migration Flyway appliquée ne se défait pas en revenant à l'ancienne image ; restaurer le dump si le schéma doit revenir en arrière.

## Migration V49 : clés étrangères de `production_variable` et `webhook_appel`

La migration Java `V49__variables_et_webhooks_sans_cles` retire trois clés étrangères (`production_variable.production_id` et `webhook_appel.production_id` vers `production`, `production_variable.run_id` vers `run`) : en mode redis, productions et runs vivent dans Redis. Chaque `ALTER TABLE ... DROP CONSTRAINT` prend brièvement un **verrou exclusif sur `production` et `run`** : déployer hors pic. La migration fixe `lock_timeout = 10s` (PostgreSQL) : derrière une transaction longue elle échoue plutôt que de bloquer le moteur, et il suffit de redéployer. Elle échoue aussi si une clé attendue est introuvable (schéma inattendu). Chaque clé retirée est journalisée (`V49 : clé étrangère … retirée`). Plus de cascade ni de `SET NULL` en base : l'application supprime les variables et détache les appels de webhook avant de supprimer une production.

## Migration V24 : index trigramme de la recherche

La migration Java `V24__index_recherche_trigramme` crée l'extension `pg_trgm` (rôle propriétaire de la base suffisant, l'extension est « trusted » depuis PostgreSQL 13) puis des index GIN sur `job`, `connexion`, `calendar`, `variable`. `CREATE INDEX` non concurrent : les écritures sur ces tables attendent la fin de la construction (secondes à quelques minutes selon la volumétrie ; chronométrer sur une copie, voir l'incident V21). Si l'extension ne peut pas être créée, la migration passe quand même (message `[V24]` dans les journaux) et la recherche fonctionne sans index ; pour les créer plus tard : `CREATE EXTENSION pg_trgm;` par un administrateur, puis rejouer les `CREATE INDEX` de la classe.

## Export/import et promotion (`schedctl`)

`scripts/schedctl` (export YAML, import, promotion d'un environnement à l'autre). Avec `scheduler.publication.proposition-obligatoire=true`
(défaut), **import et promotion ne publient pas** : chaque chaîne reçoit une proposition (action `PROPOSEE`, `propositionId`) à
vérifier puis publier depuis l'écran des MEPs par un titulaire du droit MEP ; une chaîne absente de la cible est créée vide.
`--secret` est refusé dans ce mode (400) : un secret déjà présent dans la cible est conservé, sinon le créer d'abord dans la cible.
`--dry-run` ne crée ni chaîne, ni proposition, ni trace d'audit. Avec `false`, publication directe (`CREEE` / `MISE_A_JOUR`).
Détails : `docs/superpowers/specs/2026-11-16-export-import-promotion-design.md`.

## Rétention des données

Une tâche `PurgeRetention` (thread `retention`, hors pool `@Scheduled`) supprime par lots bornés (500 lignes, une transaction par lot, au plus 200 lots par catégorie et par passage) : productions terminées (runs compris, jamais `PENDING`/`RUNNING`), sorties de runs, audit, propositions décidées. Elle ne tourne que sur la réplique qui détient le lease moteur ; le passage suivant reprend où le précédent s'est arrêté.

| Réglage (`scheduler.retention.*`) | Défaut | Rôle |
|---|---|---|
| `productions-jours` | 90 | plancher 7 j (le rattrapage regarde 48 h) |
| `logs-jours` | 30 | `run.output_ref` remis à NULL |
| `audit-jours` | 365 | table `audit_log` |
| `propositions-jours` | 180 | propositions `PUBLISHED`/`WITHDRAWN`/`REJECTED` |
| `lot-taille`, `max-lots-par-passage`, `pause-entre-lots-ms`, `intervalle-minutes` | 500, 200, 50, 60 | cadence |
| `enabled` | true | passage automatique |

Valeur <= 0 : catégorie conservée sans limite. API (droit ADMINISTRATION) : `GET /api/v1/admin/retention` (réglages et dernier passage, quelle que soit la réplique), `POST /api/v1/admin/retention/run` (passage immédiat ; 409 si déjà en cours sur cette réplique ; audit `PURGE_RETENTION`, compteurs seulement). Métriques : `scheduler_retention_purged_total{categorie}`, `scheduler_retention_errors_total`, `scheduler_retention_duration_seconds`. Un lot en échec est annulé et compté en erreur : surveiller `scheduler_retention_errors_total`.

## Exécution cyclique (occurrences de production)

Un déclencheur `CYCLIC` (ex. `cycleSeconds=60`) crée une production par cycle : `production.occurrence` vaut 0 pour la première de la date de production, puis 1, 2, ... (unicité `chain_id, date_production, occurrence`, migration V33). Comme VTOM, un cycle ne chevauche jamais le précédent : si une production de la chaîne est encore `PENDING`/`RUNNING` au créneau suivant, le créneau est ignoré (log debug, compteur `scheduler_cycles_sautes_total{environnement,chaine,motif="limite"}` ; `motif="contre_pression"` pour un créneau ignoré par la contre-pression du moteur, #259) ; un compteur qui monte signifie que la chaîne dure plus que son cycle. Le lancement manuel (`fire`), CRON et webhook restent idempotents par chaîne et date.

Volume : 400 chaînes cycliques à 60 s produisent environ 576 000 productions (et autant de runs par étape) par jour. Régler `scheduler.retention.productions-jours` en conséquence (la valeur par défaut conserve ces lignes longtemps : la table `production` et surtout `run` grossissent vite) ; la purge traite 500 productions par lot et 200 lots par passage au plus, soit 100 000 par passage : vérifier qu'elle suit le rythme (`scheduler_retention_purged_total`). Les lectures du tick portent sur les statuts actifs (`idx_production_status`) et sur l'index unique `(chain_id, date_production, occurrence)`.

## Création anticipée des productions (`scheduler.creneaux.anticipation-ms`)

Mesuré à 800 chaînes CYCLIC à 30 s : créer les 800 productions à l'instant du créneau prenait 2,3 s, d'où un retard de démarrage des têtes d'environ 3,4 s. Le moteur crée donc les productions EN AVANCE : les créneaux CRON / CYCLIC dans `]maintenant ; maintenant + anticipation]` sont matérialisés dès maintenant (défaut 10 000 ms ; `0` = création à l'heure, comportement historique ; variable `SCHEDULER_CRENEAUX_ANTICIPATIONMS`).

- **Production anticipée** : statut `PENDING`, runs `WAITING`, `production.scheduled_at` (migration V34, exposé par `/productions`) et `run.scheduled_at` = instant du créneau, dans le futur. Les productions créées à l'heure (manuel, webhook, sous-chaîne, rattrapage) ont `scheduled_at` nul.
- **Garde de démarrage** : `RunScheduler` ne lit pas les productions dont `scheduled_at` est futur (`ProductionRepository.chargerDues`) ; aucun run (tête, aval, porte, sous-chaîne) n'en sort de `WAITING` avant l'heure. Elles ne comptent pas non plus pour le tick rapide (`hasActiveProductions`) : pas de boucle pendant l'attente.
- **Réveil** (`ReveilCreneaux`) : un réveil à `T - anticipation` crée les productions, un second à `T` passe les têtes `PENDING` puis `RUNNING` par lot (avancement seul, sans recalcul des déclencheurs). Le tick complet reste le filet et ne crée jamais deux fois un créneau (`last_fired_at` = horizon de création).
- **Cycle précédent encore actif** : un créneau CYCLIC à venir n'est pas créé tant que la production précédente de la chaîne est active ; il est réévalué à son heure (`last_fired_at` s'arrête à `T - 1 ms`), exactement comme avant. Pas de compte dans `scheduler_cycles_sautes_total` tant que le créneau n'est pas passé.
- **Changement de conception avant l'heure** : toute modification d'un élément de la chaîne (publication, déclencheur modifié/désactivé/supprimé, étape, lien, variable, alerte : tout ce qui bumpe `chain.version`) SUPPRIME les productions anticipées de la chaîne (et celles de ses chaînes aval créées par lien) et ramène `last_fired_at` à maintenant ; le moteur recrée alors les créneaux avec la conception publiée. Audit `CANCEL_ANTICIPATED_PRODUCTIONS` (cible `chain <id>`), métrique `scheduler_productions_anticipees_annulees_total`. Une production anticipée ne provoque jamais le 409 « production en cours » d'une publication (une production déjà démarrée, elle, le provoque toujours).
- **Métriques** : `scheduler_productions_anticipees_total` (créées d'avance). Le retard SLA reste mesuré depuis `scheduledAt` : avec l'anticipation, il ne contient plus le temps de création.
- **À savoir** : un lancement manuel (`fire`) d'une chaîne qui a une production anticipée pour la même date renvoie cette production (elle part à son heure, au plus 10 s plus tard) ; les jauges de parallélisme comptent les runs `WAITING` anticipés ; si on repasse l'anticipation à 0, les productions déjà créées partent à leur heure.

### Remise des runs AGENT à l'heure (réplique des agents) et LANCER préparés

Mesuré en production (800 chaînes CYCLIC à 30 s, 2 agents de 300 places, agents connectés à la réplique SANS le lease) : les têtes SHELL / HTTP / SSH démarraient à T + 0,5 s, les têtes AGENT avec 3,9 s de retard moyen. La remise ne commençait que vers T + 1 s (`PENDING` posé par le moteur vers T + 0,5 s, puis relecture de l'outbox toutes les 500 ms par la réplique des agents) et durait 2 à 3 s (préparation des LANCER 1,3 à 1,9 s pour 200 runs). Trois mécanismes la ramènent à T + moins de 0,5 s (`PreparationAnticipee`, `CacheLancers`, `RemiseDesRuns`).

- **Réveil local à l'heure** : la réplique qui tient la session d'un agent balaie (`scheduler.agents.preparation-scan-ms`, 500 ms, et à chaque création de production) les étapes de tête `WAITING` des productions anticipées de SES agents, et programme un réveil à `scheduled_at` par couple (agent, créneau). À T, `RemiseDesRuns.signalerALHeure` lance une remise qui n'attend ni le moteur ni l'outbox. `scheduler.agents.preparation-scan-ms=0` désactive les réveils et la préparation (retour au seul chemin normal).
- **Voie WAITING -> RUNNING** : à ce réveil, la remise prend directement en `WAITING -> RUNNING` (un seul CAS SQL dans `RunStateService.remettreAgentLot`, commité avant le `LANCER`) les étapes de tête d'une production échue. Le CAS ne réussit que si, dans la même instruction : l'étape n'a aucune dépendance, le job est un AGENT de cet agent sans priorité ni ressource (jetons), pas de retry en attente, la production est `PENDING`, sans parent (hors sous-chaîne), `scheduled_at` échu, et sa chaîne n'a aucun lien entrant (pas de barrière entre applications). Un run `HELD` ou `SKIPPED` n'est pas `WAITING` : jamais pris. Étapes avec dépendances amont, ressources, priorité, retries : chemin normal du moteur (`PENDING` puis signal). Aucun run n'est remis avant T (garde `scheduled_at <= maintenant`, horloge du serveur). Le moteur et la remise ne se gênent pas : chacun est un CAS sur `WAITING` (celui qui perd ne fait rien). Après l'envoi, la remise passe la production `PENDING -> RUNNING` (CAS idempotent, comme la fin de passe du moteur). Les places (`runs_max`), la suspension, l'agent figé, la mesure SLA et l'audit sont ceux de la remise normale.
- **LANCER préparés** : pendant la fenêtre, le script, les arguments, les variables résolues par lot et le délai de ces têtes sont construits à l'avance et gardés en mémoire (`CacheLancers`, borné par `scheduler.agents.lancer-prepare-max`, 5000, et par `scheduler.agents.lancer-prepare-secondes`, 60 s ; jamais persisté ni journalisé, il contient des secrets). À T, le LANCER n'est utilisé que si le run lu en base correspond encore : même production et créneau, même `chain.version`, même job (script, délai, nom), même empreinte de variables (nombre, somme des id et des compteurs de modification `variable.maj_version`, migration V35, des variables d'application, de chaîne et de production). Sinon il est reconstruit comme avant. La validation passe par la base car une annulation, une publication ou une variable modifiée sur l'autre réplique ne peut pas appeler ce cache. Le `lancementId` est toujours généré à la remise.
- **Résolution groupée** : `VariableService.resolveLot` fait au plus 4 requêtes `IN (...)` par paquet de runs, quel que soit le nombre de productions (200 runs de 200 productions : 800 requêtes run par run, 4 en lot).
- **Journal** : `Remise de N runs à l'agent X (déclencheur a_l_heure, préparation A ms, CAS B ms, envoi C ms, dont P à l'heure, Q LANCER pris dans le cache)`.
- **Métriques** : `scheduler_agent_runs_remis_total{declencheur="a_l_heure"}` (runs pris par la voie WAITING), `scheduler_agent_remise_declenchee_total{declencheur="a_l_heure"}`, `scheduler_agent_lancer_prepares_total{resultat=utilise|perime|invalide}` : `invalide` fréquent = chaînes ou variables modifiées juste avant les créneaux ; `perime` fréquent = durée de vie trop courte ou balayage trop précoce.
- **Si l'agent se connecte après T - anticipation** ou si un balayage est manqué : rien n'est perdu, le moteur passe l'étape `PENDING`, l'outbox ou la relecture (5 s) déclenche la remise normale.

## Haute disponibilité : deux répliques et reprise après crash

- **Une seule réplique pilote** : le tick, le tick rapide, les dépassements de durée, la réconciliation, la surveillance des agents et la purge exigent le lease moteur (`EngineLease`, token de fencing `epoch`). Si la réplique porteuse meurt, l'autre prend le lease à l'expiration (`scheduler.lease-ttl-ms`) et reprend le tick ; `reconcileOrphans` traite les runs SHELL/HTTP laissés orphelins. Une réplique qui a perdu le lease est écartée par l'`epoch` (ses écritures de fencing échouent).
- **Sans état** : REST (JWT), outbox temps réel (V12), remise aux agents de la réplique, matérialisation des calendriers au démarrage (idempotente).
- **Kubernetes** : `replicas: 2`, `RollingUpdate` (surge 1, indisponible 0), `PodDisruptionBudget` `minAvailable: 1` (`k8s/pdb.yaml`), anti-affinité douce par nœud, arrêt en douceur (`server.shutdown=graceful`, `preStop` 10 s).
- **Test de bascule** : `kubectl -n app0000 delete pod <porteur>` ; vérifier dans les journaux de l'autre « Lease moteur acquis par ... » dans le délai du TTL, et que les productions continuent d'avancer.

## Métriques de SLA d'ordonnancement

L'étiquette `environnement` (code de l'environnement de l'application) remplace l'ancienne étiquette `application` (code de l'ancien regroupement, supprimé) ; `chaine` reste le nom de l'application. Mettre à jour les requêtes et alertes personnalisées (le tableau de bord du dépôt l'est). `scheduler_cycles_sautes_total{environnement,chaine}` suit la même règle.

Mesure seule (aucun effet sur le moteur), exposée sur `/actuator/prometheus`, tableau de bord Grafana `k8s/grafana-dashboard-app0000.yaml` (rangées SLA, Exécution, Moteur ; variables `environnement`, `chaine`, `type`).

| Métrique | Tags | Sens |
|---|---|---|
| `scheduler_run_retard_demarrage_seconds` (histogramme) | `environnement`, `chaine`, `type`, `origine`, `position` | retard de démarrage d'un run (premier essai) |
| `scheduler_sla_demarrages_total` | `environnement`, `chaine`, `origine` | runs mesurés (dénominateur du SLA) |
| `scheduler_sla_depasse_total` | `environnement`, `chaine`, `origine` | runs démarrés au-delà de `scheduler.metriques.sla-demarrage-ms` (défaut 1000) |
| `scheduler_run_duree_seconds` (histogramme) | `environnement`, `chaine`, `type`, `statut` | durée de la dernière tentative d'un run terminé |
| `scheduler_run_depassement_fin_seconds` (histogramme) | `environnement`, `chaine`, `type` | durée réelle moins durée prévue, bornée à 0 ; absent si durée prévue inconnue |

- **Retard** : `startedAt` moins l'instant où le run pouvait partir. Étape de tête (`position="tete"`) : le créneau du déclencheur (`scheduledAt`). Étape en aval (`position="aval"`) : la fin du dernier prédécesseur de la production (ou le créneau s'il est plus tardif) ; l'attente des prédécesseurs n'est pas un retard d'ordonnancement. **L'attente de jetons de ressources est exclue** : l'instant de référence est repoussé au dernier `ressource_jeton.acquis_le` du run (un run sans ressource est inchangé). La mesure des paquets (CAS par lot) est faite après le commit, hors du fil critique (file bornée) ; une mesure refusée par file pleine est comptée dans `scheduler_sla_mesures_perdues_total`.
- **Retries exclus** : seul le premier essai est mesuré (le délai d'un retry est un backoff voulu).
- **`origine`** : `planifie` ; `sous_chaine` (production fille) ; `reprise` quand le retard dépasse `scheduler.metriques.retard-max-ms` (défaut 1 h : reprise opérateur, relance, rattrapage — `scheduledAt` ancien). Un lancement manuel n'est pas distinguable d'un créneau (il compte en `planifie`, retard proche de 0). Les tableaux et l'alerte excluent `reprise`.
- **Réglages de l'ordonnancement à l'heure des créneaux** : `scheduler.reveil-creneaux.enabled` (true) réveille le moteur à l'instant exact du prochain créneau (passage `type=creneaux`) ; `scheduler.creation-threads` / `scheduler.demarrage-threads` (défaut 16 ; 400 en prod via `SCHEDULER_CREATIONTHREADS` / `SCHEDULER_DEMARRAGETHREADS`) fixent le parallélisme de création des productions et de démarrage des runs ; `scheduler.creation-lot` (20) et `scheduler.demarrage-lot` (50) fixent le nombre de chaînes / runs par transaction (1 = un commit par élément). Le parallélisme effectif est borné par le pool Hikari (230 par réplique) moins 10 % de réserve : chaque tâche n'emprunte qu'une connexion à la fois et attend la sienne (aucun interblocage, pas d'erreur tant que les passages durent moins que `connection-timeout`). La latence venait des commits (fsync) payés en série : mesure sur 60 chaînes dues au même créneau, 60 commits de création et 180 de démarrage avant, 2 et 6 avec lots de 50. Le panneau « Durée des passages du moteur » (rangée Moteur) suit `scheduler_tick_duree_seconds`. Désactivation de secours : `reveil-creneaux.enabled=false`, `*-threads=1`, `*-lot=1`.
- **Limite connue du tick de 30 s** (levée par le réveil des créneaux, conservée pour le filet) : les productions sont créées à chaque tick de 30 s, donc un créneau accuse jusqu'à ~30 s de retard (visible désormais dans `position="tete"`) ; les étapes en aval partent au tick rapide (2 s) ou au réveil de fin de run. Ce délai est constaté, non corrigé.
- La durée prévue est celle d'`ExpectedDurationService` relue à la terminaison (le run DONE_OK courant fait partie de ses 10 échantillons). Les quantiles `histogram_quantile` sont bornés par les buckets (retard : 0,1 / 0,25 / 0,5 / 1 / 2 / 5 / 10 / 30 / 60 / 300 s).

PromQL utiles :

```promql
# p95 du retard par chaîne (créneaux seulement)
histogram_quantile(0.95, sum by (le, chaine) (rate(scheduler_run_retard_demarrage_seconds_bucket{origine!="reprise", position="tete"}[15m])))
# % de runs démarrés dans le seuil sur 1 h
100 * (1 - sum(increase(scheduler_sla_depasse_total{origine!="reprise"}[1h])) / sum(increase(scheduler_sla_demarrages_total{origine!="reprise"}[1h])))
# taux d'échec par chaîne
sum by (chaine) (rate(scheduler_run_duree_seconds_count{statut="DONE_KO"}[1h])) / sum by (chaine) (rate(scheduler_run_duree_seconds_count[1h]))
```

Alerte `SchedulerRetardDemarrageEleve` (`k8s/prometheus-rule.yaml`) : p95 > 5 s sur 15 min, limitée aux étapes en aval (sur les têtes de chaîne le tick de 30 s la déclencherait en permanence).

## Supervision des agents

Le superviseur (processus à côté de l'agent) met à jour, désactive et désinstalle l'agent à la demande de l'administrateur. Il doit avoir contacté le serveur dans les 2 dernières minutes (`superviseurPresent`), sinon toute demande répond 409.

### Déposer un paquet
`curl -H "Authorization: Bearer <jeton OIDC>" -F fichier=@agent-1.4.0.jar https://<hôte>/api/v1/agents/paquets` (droit `ADMINISTRATION:WRITE`). La version est lue dans le manifeste du jar ; redéposer le même contenu est sans effet (idempotent), un contenu différent sous une version déjà déposée est refusé (409). `GET /api/v1/agents/paquets` liste les paquets ; l'écran des agents affiche `versionDisponible` quand un paquet est plus récent que la version de l'agent.

### Mettre à jour
- Un agent : `POST /api/v1/agents/{id}/mise-a-jour` `{"version":"1.4.0"}` ; plusieurs : `POST /api/v1/agents/mise-a-jour` `{"ids":[1,2],"version":"1.4.0"}` (un résultat par agent, les agents sans superviseur sont sautés avec un motif). Une demande répond aussi 409 (« une mise à jour de l'autre service est en cours ») tant que la mise à jour du superviseur est en `DEMANDEE`..`VERIFICATION`. `POST /agents/{id}/mise-a-jour/annuler` n'est possible que pour une demande encore en `DEMANDEE` (sinon 409).
- Le superviseur télécharge le paquet (empreinte `X-Sha256` vérifiée), installe, redémarre le service, puis rapporte.

### Désactiver, activer, désinstaller
- Désactiver : suspend l'agent puis arrête le service ; refusé (409) si des runs tournent, sauf `{"forcer":true}`. Activer : relance le service et reprend l'agent.
- Désinstaller (droit `ADMINISTRATION:WRITE`) : même contrôle des runs ; `{"supprimerDonnees":true}` efface aussi les données locales de l'agent. Une fois `desinstalle` vrai, l'agent a disparu de la machine ; son enregistrement reste sur le serveur jusqu'à sa suppression (le serveur ne refuse pas pour autant une reconnexion avec son jeton).

### États de mise à jour (`majEtat`)
`AUCUNE` rien en cours ; `DEMANDEE` en attente que le superviseur la lise ; `TELECHARGEMENT`, `INSTALLATION`, `VERIFICATION` étapes rapportées ; `REUSSIE` la version installée est la cible ; `ECHEC` voir `majMessage`.

### En cas de panne
- `ECHEC` : lire `majMessage` (empreinte, espace disque, service non redémarré) et les journaux du superviseur sur la machine, corriger, puis relancer la mise à jour (nouvelle demande). L'ancienne version reste en place tant que le service n'a pas été basculé.
- Superviseur absent (409) : vérifier que son service tourne sur la machine et qu'il joint le serveur avec le bon jeton ; la demande n'est pas mise en file, la renvoyer une fois `superviseurPresent` revenu.
- Demande bloquée en `DEMANDEE` : annuler (`/mise-a-jour/annuler`) puis redemander. Demande bloquée en `TELECHARGEMENT`/`INSTALLATION`/`VERIFICATION` (superviseur mort en cours de route) : annuler, désactiver, désinstaller et une nouvelle demande répondent 409 ; utiliser `POST /api/v1/agents/{id}/mise-a-jour/abandonner` (droit `AGENT:WRITE`), permis seulement si le superviseur est absent ou si le dernier rapport date de plus de 15 minutes (sinon 409). L'état passe en `ECHEC` (« abandonnée par <opérateur> », version cible conservée) ; relancer ensuite la mise à jour après avoir vérifié la machine. Un rapport périmé (ancien `ordreId`) est ignoré par le serveur.
- Activer est une retraite : `POST /agents/{id}/activer` annule une désactivation ou une désinstallation demandée mais pas encore exécutée, même si le superviseur est absent ; il répond 409 pendant une mise à jour en cours (agent ou superviseur, y compris `DEMANDEE`, même sur un agent déjà actif) ou si l'agent est déjà désinstallé, et ne change rien (ni ordre ni audit) si l'agent est déjà actif. Les actions sans effet (désactiver un agent déjà désactivé, redemander la même désinstallation) sont idempotentes.
- Réinstaller un agent désinstallé : l'enregistrement reste sur le serveur avec `desinstalle` vrai et un ordre inerte. Régénérer le jeton (`POST /agents/{id}/jeton`) réinitialise l'état de supervision (actif, ni désinstallation ni version cible, suspension levée), puis réinstaller l'agent et son superviseur sur la machine avec le nouveau jeton.

### Mettre à jour le superviseur
Quand `superviseurVersionDisponible` est renseignée (un paquet plus récent que la version du superviseur), l'agent peut mettre à jour son propre superviseur : `POST /api/v1/agents/{id}/superviseur/mise-a-jour` `{"version":"1.4.0"}` (plusieurs : `POST /api/v1/agents/superviseur/mise-a-jour`, droit `AGENT:WRITE`). Cette cible est indépendante de la mise à jour de l'agent (état `superviseurMajEtat`, message `superviseurMajMessage`).
- **Conditions** : agent **en ligne** et **capable** (`agentCapableMajSuperviseur` vrai) ; sinon 409. `agentCapableMajSuperviseur` lit la colonne `capacites` (non effacée à la déconnexion ; la demande exige donc en plus l'agent en ligne). Jamais deux services remplacés en même temps : 409 tant que l'autre cible est en `DEMANDEE`, `TELECHARGEMENT`, `INSTALLATION` ou `VERIFICATION` (annuler la demande `DEMANDEE` lève le blocage) ; désactiver, désinstaller et activer répondent 409 pendant une mise à jour du superviseur, et la demande répond 409 si l'agent est désactivé ou en désinstallation. Un agent ancien n'est pas capable : le mettre d'abord à jour par son superviseur (mise à jour de l'agent), puis demander celle du superviseur.
- **États** : `DEMANDEE` ordre en attente d'envoi (renvoyé à la reconnexion de l'agent) ; `TELECHARGEMENT`, `INSTALLATION`, `VERIFICATION` étapes rapportées par l'agent ; `REUSSIE` le superviseur interrogé annonce la version cible ; `ECHEC` voir `superviseurMajMessage`.
- **Bloquée** : `DEMANDEE` -> `/superviseur/mise-a-jour/annuler`. Commencée (agent déconnecté en cours de route) : `/superviseur/mise-a-jour/abandonner`, permis si l'agent est hors ligne ou sans rapport depuis 15 minutes ; puis vérifier la machine et relancer. Si le superviseur et l'agent sont tous deux morts, aucun ne peut réparer l'autre : réinstaller.

## Arrêt propre (vidange) du serveur et des agents

Spec : `docs/superpowers/specs/2026-11-18-arret-propre-design.md`.

**Serveur.** Au SIGTERM (redéploiement, `kubectl delete pod`), l'instance se vide avant de s'arrêter : elle libère le
lease (l'autre réplique devient leader et lance les nouveaux runs), passe non prête, ferme les sessions des agents (ils
se reconnectent à l'autre réplique), puis attend la fin de ses runs locaux (SHELL, HTTP, SSH…) jusqu'à
`scheduler.vidange.max-secondes` (900 s). Au-delà, ils sont arrêtés et échouent avec le motif « délai de vidange
dépassé » (retries appliqués). `terminationGracePeriodSeconds: 960` couvre ce délai.

- Instances : `GET /api/v1/instances` (leader, état, runs locaux en cours).
- Vidange manuelle sans arrêt : `POST /api/v1/instances/{id}/vidange` (409 s'il n'y a pas d'autre instance active),
  annulation : `POST /api/v1/instances/{id}/reprendre`. État `VIDEE` = plus aucun run, l'instance peut être arrêtée.
- Un run local dont l'instance est morte (crash, OOM) échoue dès que l'instance n'a plus de battement depuis 30 s
  (`scheduler.vidange.silence-max-secondes`), au lieu de 20 min auparavant.

**Agent.** Une mise à jour suspend l'agent et n'est livrée au superviseur qu'une fois ses runs terminés ; la suspension
est levée à la fin de la mise à jour. Pour désactiver ou désinstaller un agent qui a des runs en cours sans les tuer :
`POST /api/v1/agents/{id}/desactiver` avec `{"vidange": true}` (l'arrêt est livré à zéro run ; `forcer` reste immédiat).
`systemctl --user stop|restart app0000-agent` ou l'arrêt du service Windows vident aussi l'agent (message `VIDANGE`,
agent ≥ PR agent #10) ; la suspension posée est levée à son retour.

## Suppression de l'ancien regroupement « application » (V39 à V44)

Spec `docs/superpowers/specs/2026-11-19-suppression-regroupement-design.md`. Il n'existe plus que trois niveaux : environnement, application (la chaîne), job. La table `application` et toutes les colonnes `application_id` disparaissent ; **aucune notion de groupe ne les remplace**.

**Avant de déployer (obligatoire)**

0. **Déploiement sans chevauchement des versions** : `k8s/deployment.yaml` (Deployment `app`, namespace `app0000`, 2 répliques, `RollingUpdate` avec `maxSurge: 1`, `maxUnavailable: 0`) fait cohabiter l'ancienne et la nouvelle version pendant la mise à jour, or V39 à V44 suppriment des colonnes et la table `application` que l'ancienne version lit : elle tomberait en erreur. Ne pas modifier `deployment.yaml` pour cela ; procéder ainsi :
   1. sauvegarder la base (point 1 ci-dessous) ;
   2. l'Application ArgoCD `app0000` (`docs/argocd-app.yaml`) a `automated` avec `selfHeal: true` et `prune: true` : ArgoCD remet `replicas: 2` et resynchronise tout seul. **Suspendre l'auto-sync** avant de toucher aux répliques : `kubectl -n argocd patch application app0000 --type merge -p '{"spec":{"syncPolicy":{"automated":null}}}'` (ou désactiver l'auto-sync dans l'interface) ;
   3. arrêter l'ancienne version : `kubectl -n app0000 scale deploy/app --replicas=0` puis attendre la fin des pods (`kubectl -n app0000 get pods -l app=app -w`, arrêt propre jusqu'à 960 s : vidange des runs). À défaut, `--replicas=1` et attendre l'arrêt de la seconde réplique, en acceptant qu'un tick tourne sur l'ancienne version jusqu'à la nouvelle ;
   4. fusionner la PR (le job `deploy` pousse l'image et met à jour le manifeste), puis synchroniser ArgoCD à la main (`argocd app sync app0000` ou l'interface) : `replicas` revient à 2 par le manifeste, la migration s'exécute au démarrage du premier pod (le second attend le verrou Flyway) ; si `replicas` est resté à 0, `kubectl -n app0000 scale deploy/app --replicas=1` d'abord, puis 2 une fois le premier pod prêt ;
   5. vérifier : pods `Ready`, `GET /actuator/health`, audit `MIGRATION_SANS_REGROUPEMENT` ;
   6. **réactiver l'auto-sync** : `kubectl -n argocd patch application app0000 --type merge -p '{"spec":{"syncPolicy":{"automated":{"prune":true,"selfHeal":true}}}}'`.
   Pendant cette fenêtre le service est indisponible (planifications manquées rattrapées par la politique de rattrapage) : choisir un créneau calme.
1. **Sauvegarder la base** (dump PostgreSQL ou snapshot CloudNativePG) : les migrations V39 à V44 ne se rejouent pas en arrière.
2. Savoir que **V43 supprime** les jobs sans propriétaire qui n'ont ni étape ni run (leurs noms sont dans l'audit `MIGRATION_SANS_REGROUPEMENT`) et que V42 renomme les connexions et calendriers en doublon dans un même environnement (`<nom> (<ancien code>)`).
3. Le changement d'API n'est **pas rétrocompatible** pour le front (`/applications`, `application.code`, `applicationId`, `groupe`, `applicationCode`, filtre et répartition `application` de la page Runs). Ordre : sauvegarde, fusion et déploiement du **back**, puis fusion et déploiement du **front aussitôt** (fenêtre courte où certains écrans s'affichent mal). Les migrations sont transactionnelles ; sur la base de production le démarrage peut durer plus longtemps (sonde de démarrage : voir « Déploiement : migrations longues »).

**Contrôle après la migration**
- Audit `MIGRATION_SANS_REGROUPEMENT` (écran Audit ou `GET /audit?q=MIGRATION_SANS_REGROUPEMENT`) : **droits élargis** (un droit d'ancien regroupement sur `CONNEXION`, `CALENDRIER` ou `RESSOURCE` devient un droit sur **tout l'environnement** : un profil qui n'avait la connexion que de `FIN` dans `_OLD_` les voit toutes), jobs supprimés, connexions et calendriers renommés. **L'administrateur doit relire les profils listés** (écran Administration) et resserrer au besoin.
- Les droits d'application d'un ancien regroupement sont devenus `APP:<id>` sur chaque application qui en était issue (aucun élargissement pour les types d'application).
- Connexions copiées : une connexion désignée par un job dont l'application était déjà dans un autre environnement a été copiée dans cet environnement (même `secret_ref`, aucune valeur de secret) et listée dans l'audit `MIGRATION_SANS_REGROUPEMENT` (V42) ; supprimer les originaux devenus inutiles à la main.
- Connexions renommées : relire les jobs concernés (le champ `connexion` du `taskPayload` a été réécrit) ; une version de conception antérieure à la migration, restaurée, peut demander de corriger le nom de connexion (la validation le signale).
- Secrets : inchangés. Les connexions migrées acceptent encore leur ancien préfixe (`prefixe_secret_herite`) ; les nouvelles utilisent le code d'environnement.
- Sous-chaînes : V43 a réécrit en `{"chainId":…}` les payloads `{"chain":"nom","application":"CODE"}` (nom + ancien regroupement) ; ceux dont la cible était introuvable ou ambiguë sont listés dans l'audit (cible `sous-chaines`) et à corriger à la main ; un champ `application` restant qui ne désigne aucun environnement est refusé. Préférer `{"chain":"nom","environment":"CODE"}` ou `{"chainId":12}`.
- Export/import (`schedctl`) : l'archive désigne l'environnement par son code ; le champ `groupe` des archives antérieures est ignoré.
- Métriques : étiquette `application` remplacée par `environnement` (voir « Métriques de SLA d'ordonnancement »).

**Retour arrière** : restaurer la sauvegarde puis redéployer l'image précédente (back et front ensemble).

## Page Runs : migrations et réglages

- **V37** fait deux `ALTER TABLE run ADD COLUMN` (`fin_enregistree_le`, `retard_ms`) : instantanés sous PostgreSQL, mais ils prennent un verrou exclusif bref et **attendent donc la fin des transactions longues** sur `run`. Les mettre en production hors d'un abort de production ou d'un tick en cours.
- **V38** crée les index de `run` en `CREATE INDEX CONCURRENTLY` (migration Java hors transaction). Un échec laisse un index `INVALID` : la migration le détecte (`pg_index.indisvalid`), le supprime et le recrée au rejeu.
- `scheduler.runs.cumul-marge-ms` (120000) : délai avant qu'une fin soit cumulée ; ne pas le réduire sous la durée des plus longues transactions (abort d'une production entière, tick).
- `scheduler.runs.stats-cache-ms` (2000, 0 = désactivé) : cache des statistiques par filtres et portées.

## PostgreSQL haute disponibilité (CloudNativePG)

Manifeste de référence : `k8s/cnpg/cluster.yaml` (cluster `scheduler-pg`, 3 instances, anti-affinité). **Rien n'est appliqué** et Argo CD ne synchronise pas ce sous-répertoire. Procédure :
1. Installer l'opérateur CloudNativePG, puis `kubectl apply -f k8s/cnpg/cluster.yaml`.
2. Sauvegarde du Postgres actuel (`pg_dump -Fc`, voir « Déploiement ») et arrêt des écritures (`kubectl -n app0000 scale deploy/app --replicas=0`).
3. Restauration dans le service `scheduler-pg-rw` (`pg_restore`), puis changer `DB_URL` pour `jdbc:postgresql://scheduler-pg-rw.app0000.svc.cluster.local:5432/scheduler` et les identifiants (secret `scheduler-pg-app` généré par l'opérateur, à reporter dans `scheduler-db`).
4. Remonter à 2 répliques et vérifier `/actuator/health`.
5. **Retour arrière** : remettre l'ancien `DB_URL` ; l'ancien Postgres reste intact tant qu'il n'est pas supprimé (les écritures faites depuis la bascule sont perdues).

## Jobs simulés (tests de charge, type `SIMULE`)

Pour charger le moteur sans exécuter de vrais jobs (ticket #127). Un job `SIMULE` n'exécute rien : son run dure un temps
tiré au sort puis réussit ou échoue. Tout le reste du moteur (déclencheurs, CAS, retries, liens, lease, temps réel) est réel.

- **Activation** : `SCHEDULER_SIMULATION_ENABLED=true` sur le Deployment de l'environnement de charge **uniquement**.
  Ne jamais l'activer en production : des jobs factices y passeraient pour des traitements réussis.
- **Payload** : `{"dureeMs":30000,"jitterMs":10000,"tauxEchec":0.05}` → durée uniforme dans `[20 s, 40 s]`, 5 % d'échecs
  (code 1). Le délai du job (`timeoutSeconds`) s'applique (code 124). Champs facultatifs, champs inconnus refusés.
- **Mode** : `"mode":"poll"` (défaut, aucun thread) ou `"mode":"thread"` : le run occupe un thread d'exécution
  (`scheduler.worker-threads`) pendant sa durée, comme un SHELL ; au-delà, les runs restent PENDING (« en attente d'un
  thread d'exécution SIMULE »). Sert à charger les places d'exécution et le lancement par lot.
- **Reproductible** : même id de run et même tentative = même durée et même issue.
- **Coût (mode poll)** : aucun thread ni processus par run ; la fin arrive à l'échéance par un minuteur (un seul fil pour
  tous les runs), comme celle d'un vrai job, et réveille le moteur. Le `poll` de chaque passe reste le filet (redémarrage).
- **Réglage coupé** : création refusée (400) ; un run `SIMULE` déjà en base échoue (« Aucun exécuteur disponible »).
- **Jeu de données** : `scripts/seed-100k/seed_simule.py generer|nettoyer` (README du dossier).

## Répartition du moteur Redis (N instances, #247)

- **Principe** : `scheduler.moteur.redis-hotes` liste les N Redis (`hôte:port[/base]`, séparés par des virgules ; vide = un seul Redis, `redis-hote`). Le shard d'une production est dans son identifiant (`id mod N`). Voir `docs/superpowers/specs/2026-11-25-sharding-redis-design.md`.
- **Déployer N = 2** : `k8s/redis.yaml` (StatefulSet `redis-moteur` à 2 réplicas + un Service par pod `redis-moteur-0`, `redis-moteur-1`), puis dans le Deployment `SCHEDULER_MOTEUR_REDISHOTES=redis-moteur-0:6379/1,redis-moteur-1:6379/1`.
- **Changer N, l'ordre de la liste, `redis-coordinateur` ou la fonction de hachage = vider TOUS les Redis** : (1) `kubectl -n app0000 scale deploy app --replicas=0` et attendre la disparition des pods (jamais `--force` : les sessions PostgreSQL restent ouvertes et bloquent la création) ; (2) `redis-cli -n 1 flushdb` sur **chaque** Redis ; (3) changer la configuration ; (4) relancer. La clé `app0000:shards` mémorise `shard=<i>/<N>;coord=<c>;hash=…` par instance : un écart refuse le démarrage avec « vider Redis ». Vider un seul des N Redis n'est pas détecté.
- **3 shards** (#253, essai du 2026-11-26) : à périodes ×0,5, 2 shards ≈ 72 000 à 90 000 fins/min (latence moyenne d'un PING Redis 2,2 ms, thread principal à 86 %) contre ≈ 120 000 à 3 shards (p95 démarrage 0,22 s, PING 1,2 ms). Le thread principal de Redis (scripts Lua `preparer`, `demarrer`, `terminer`, ~60 % de son temps) reste le facteur limitant ; ajouter un shard exige de vider tous les Redis et de relever `redis-hotes`. Un réplica ajouté a besoin de `fsGroup: 999` (volume neuf).
- **Limite de productions simultanées** (#256) : `GET /api/v1/admin/limites` donne le plafond global et les dérogations ; `PUT /api/v1/admin/limites/global {"plafond":3}` le règle à chaud (effet en ≤ 5 s sur toutes les répliques, sans redémarrage), `PUT|DELETE /api/v1/admin/limites/environnements/{code}` et `/applications/{id}` posent ou retirent une dérogation (valeur libre : elle peut relever ou abaisser le plafond de sa portée). Chaque application choisit sa valeur (`PUT /api/v1/chains/{id}` avec `maxProductionsSimultanees`, 1 par défaut, refusée au-dessus du plafond qui s'applique). Abaisser un plafond ne touche pas aux productions déjà actives : elles se terminent, aucune nouvelle n'est créée au-delà. Symptôme d'un plafond trop bas : `scheduler_cycles_sautes_total` monte. La somme des limites n'est PAS bornée par la capacité du moteur (≈ 150 000 fins/min mesurées) : relever un plafond global se fait par paliers en surveillant `scheduler_runs_en_cours` et le p95 de démarrage.
- **Contre-pression globale** (#259, spec `docs/superpowers/specs/2026-11-26-contre-pression-moteur-design.md`, **désactivée par défaut**) : quand le moteur est en retard, les créneaux `CYCLIC` (et eux seuls : jamais CRON, manuel, webhook, sous-chaîne) sont ignorés jusqu'au retour à la normale. Activation : `SCHEDULER_MOTEUR_CONTREPRESSION_ENABLED=true` dans le Deployment (redémarrage). Elle s'active quand le retard moyen de démarrage observé par la réplique qui détient le lease (runs démarrés sur la fenêtre courante et la précédente, `fenetre-ms` = 10 s, hors K8S_JOB) atteint `retard-entree-ms` (60 s), ou quand un plafond réglé est atteint : `plafond-runs-actifs` (runs `RUNNING` + prêts en file, tous shards) ou `plafond-productions-actives` (0 = ignoré). Elle cesse après `duree-minimale-ms` (60 s) quand le retard est sous `retard-sortie-ms` (15 s) ET chaque plafond sous `sortie-pourcent` (80 %). **Régler au moins un plafond** : un moteur totalement bloqué (aucun démarrage) a un retard observé nul. Point de départ suggéré (capacité ≈ 150 000 fins/min mesurée à 3 shards) : `plafond-productions-actives` ≈ 2 à 3 fois le nombre de productions actives d'un régime sain, à affiner en campagne. Supervision : `max(scheduler_contre_pression_active)` (1 sur la réplique qui détient le lease quand elle est active), `scheduler_contre_pression_retard_demarrage_ms`, `sum by (motif) (rate(scheduler_cycles_sautes_total[5m]))` (`motif="contre_pression"` ou `"limite"`) ; journaux WARN « Contre-pression du moteur ACTIVE (motif) » et « levée après N s ». Une activation fréquente signifie que la somme des limites dépasse la capacité : baisser les plafonds de productions simultanées (`/api/v1/admin/limites`) ou ajouter un shard. Mode `postgres` : sans effet.
- **Filets de reprise** (#256) : toutes les `reevaluation-securite-s` (300 s) le moteur réévalue périodiquement les productions actives (réinscription seulement si elles sont absentes de la file d'évaluation ; ce n'est PAS une détection de signaux perdus) et reprend les runs d'instances mortes (compteur `scheduler_moteur_orphelins_total{motif="reevaluation_periodique"|"instance_morte"|"timeout"}`, `reevaluation_periodique` est élevé sur un système sain : une production qui attend des runs ou une barrière de liens est normalement absente de la file). Après un redémarrage, le premier passage a lieu 300 s plus tard. Incident à l'origine (2026-11-26) : nœud en `MemoryPressure`, pods évincés, Redis plein puis rechargé → 8 690 productions et 2 774 runs figés ; remède manuel équivalent : remettre les productions actives dans `app0000:aEvaluer` (ZADD NX).
- **Archivage** (#253) : un fil par shard, lectures/purges/accusés d'un lot en parallèle sur `scheduler.moteur.archive-threads` (8) fils et accusés groupés (XACK/XDEL multi-identifiants) ; les cumuls `run_stat_*` d'un lot sont écrits dans un ordre déterministe (pas d'interblocage entre transactions d'archive concurrentes). Avant : un seul fil séquentiel, ~12 échanges Redis par production, ≈ 920 runs/s et un arriéré qui remplissait Redis. `archive-garde-s` à 600 dans le Deployment (défaut 172800).
- **Disque AOF** (#251) : volumes `redis-moteur` de 20 Gi, réécriture automatique à +50 % (min. 256 Mo). Un arriéré de millions de clés avait rempli 5 Gi (MISCONF, moteur à l'arrêt) ; surveiller `df -h /data`. Remise en route d'un volume plein : supprimer les fichiers de `/data/appendonlydir`, supprimer le pod (suppression normale), vider le magasin des deux instances, redémarrer les pods app. Le `volumeClaimTemplates` d'un StatefulSet existant est immuable : agrandir les PVC avec `kubectl patch pvc`.
- **Panne d'un Redis** : les chaînes de ce shard ne progressent plus, les autres continuent (battement et prise isolés par shard) ; AOF `everysec` reste la durabilité.
- **Redis injoignable à N = 1 au démarrage** : le pod démarre, la garde est retentée en arrière-plan ; à N > 1 le démarrage est refusé en nommant l'instance.
- **Tests** : `mvn test -Dtest='*Shards*,MagasinRedisTest,Ressources*Test,MoteurRedis*Test,ArchiveModeRedisTest' -Dsurefire.forkCount=1 -Dtest.redis.url=redis://hote:6379/15` (bases 15 et 14 vidées). Non exécutés par la CI par défaut.
- **Réglages par shard** : `prise-boucles`, `fins-threads`, `evaluation-threads` s'appliquent à chaque shard (N = 2 : fils ×2, vérifier le pool Hikari) ; `relais-barriere-lot`, `balayage-ressources-plafond`, `reexamen-jetons-ms`, `secours-ressources-ms`.
