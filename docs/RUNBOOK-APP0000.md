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

## Connexions (SQL_SCRIPT, SSH) et secrets

Une **connexion** (`/api/v1/connexions`) décrit une base JDBC ou une machine SSH d'une application. Elle ne
contient **jamais** de mot de passe : seulement `secretRef`, la référence de l'endroit où le lire. Les jobs la
désignent par son nom dans leur `taskPayload` : `{"connexion":"prod-db","sql":"…"}` (SQL_SCRIPT) ou
`{"connexion":"srv-batch","command":"…"}` (SSH).

Drapeaux (désactivés par défaut) : `scheduler.sql.enabled=true`, `scheduler.ssh.enabled=true`. Désactivé, un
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

## Canal temps réel (WebSocket)

L'interface reçoit des **indices** (« ce run / cette production / cette chaîne a changé ») et relit alors en REST ;
elle ne fait plus de polling toutes les 5 s. Point d'entrée : `/api/v1/ws/events` et `/api/ws/events` (WebSocket
texte). Conception : `docs/superpowers/specs/2026-11-09-temps-reel-design.md`.

Trames serveur : `HELLO` (à la connexion : le client relit tout), `RUN_UPDATED` / `PRODUCTION_UPDATED` /
`CHAIN_UPDATED` (`chainId`, `productionId`, `runId`, `status`, `ts`), `PONG`. Client : `{"action":"subscribe","chainIds":[1,2]}`
(remplace l'abonnement ; vide ou absent = toutes les chaînes lisibles), `{"action":"ping"}`. Aucune donnée métier
dans les trames. Sécurité activée : jeton OIDC en `?access_token=` (un navigateur ne peut pas poser d'en-tête),
validé comme pour le REST, événements filtrés par ACL d'application, session fermée (code 1008) à l'expiration du
jeton. Si le WebSocket tombe, le client doit revenir à un polling lent : le canal est une optimisation, jamais la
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
