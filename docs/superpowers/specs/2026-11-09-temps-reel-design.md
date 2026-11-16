# Canal temps réel (WebSocket) — conception

Date : 2026-11-09. Statut : implémenté sur `feat/realtime` (partie de `feat/connexions`). Ce document couvre le **back** ;
le client (service Angular, repli sur polling lent) est développé dans le dépôt du front, contre le contrat du §3.

## 1. Intention

Aujourd'hui l'interface relit l'état par REST toutes les 5 s. C'est coûteux (chaque onglet ouvert interroge en
permanence) et lent à réagir (jusqu'à 5 s de retard). Le canal temps réel pousse un **indice** dès qu'un run, une
production ou la conception d'une chaîne change ; le client relit alors en REST uniquement ce qui a bougé. Le même
canal servira plus tard aux agents d'exécution distants (hors périmètre ici : aucune API agent n'est définie).

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs : un point d'entrée WebSocket texte ; indices émis à chaque transition d'état de run ou de production et à
chaque changement de conception de chaîne ; filtrage par chaîne (abonnement) et par ACL d'application ; fonctionnement
avec deux répliques ; métriques ; compatible avec le reverse proxy Nginx du front.

Non-objectifs : aucune donnée métier dans les événements (le client relit en REST) ; pas de reprise sur incident
(pas d'identifiant d'événement côté client, pas de rejeu : le client qui se reconnecte relit tout) ; pas de journaux
de run en flux (autre chantier) ; pas de canal pour les agents (chantier ultérieur) ; pas de STOMP.

Anti-objectifs : un événement qui annonce un état **non validé** (annulé, jamais commité) ; une transition d'état
ralentie ou en échec à cause d'un client lent, déconnecté ou d'une panne du canal ; un jeton OIDC dans un journal ou
une URL conservée ; un événement livré à un utilisateur sans droit sur l'application de la chaîne.

## 3. Contrat (figé, un agent front développe en parallèle)

- Endpoint : `/api/v1/ws/events` **et** `/api/ws/events` (WebSocket texte, trames JSON, UTF-8).
- Serveur vers client :
  - à la connexion : `{"type":"HELLO","serverTime":"<ISO-8601>"}` ;
  - puis des indices : `{"type":"RUN_UPDATED"|"PRODUCTION_UPDATED"|"CHAIN_UPDATED","chainId":<n>,"productionId":<n|null>,
    "runId":<n|null>,"status":"<statut|null>","ts":"<ISO-8601>"}` ;
  - `{"type":"PONG"}` en réponse à `{"action":"ping"}`.
- Client vers serveur : `{"action":"subscribe","chainIds":[1,2]}` (absent ou vide = toutes les chaînes lisibles),
  `{"action":"ping"}`. Sans abonnement explicite, tout est reçu (filtré par ACL).
- `CHAIN_UPDATED` : la conception (étapes, liens, déclencheurs, variables, alerte) d'une chaîne a changé (publication
  ou écrans hérités).
- Sécurité activée : jeton OIDC en paramètre `?access_token=` (un navigateur ne peut pas poser d'en-tête sur un
  WebSocket) ; événements filtrés par ACL d'application ; session fermée à l'expiration du jeton.

Précisions de ce document qui **ne changent pas** le contrat (le client n'a pas à les connaître, elles bornent
simplement ce qu'il reçoit) : voir §5.

## 4. Approches envisagées et choix

**Transport.** (A) WebSocket brut `TextWebSocketHandler` ; (B) STOMP sur WebSocket ; (C) Server-Sent Events.
Choix **A** : le contrat est figé en trames JSON simples, STOMP ajouterait un courtier, des destinations et un
protocole de trame que le front n'utilise pas ; SSE est unidirectionnel (le futur canal des agents est
bidirectionnel) et ne sait pas fermer sur expiration de jeton sans astuce.

**Fan-out entre répliques.** Seule la réplique qui détient le lease fait avancer les runs (`Engine.tick`), mais
un navigateur peut être connecté à l'autre, et une action opérateur peut arriver sur n'importe laquelle.
(A) PostgreSQL LISTEN/NOTIFY ; (B) table d'événements « outbox » lue périodiquement ; (C) laisser chaque réplique
relire l'état toutes les N secondes (revient au polling). Choix **B** : portable H2 `MODE=PostgreSQL` (les tests
l'exécutent tels quels), aucune connexion dédiée ni gestion de reconnexion (LISTEN exige une connexion PostgreSQL
hors pool, perdue à chaque coupure, avec repli à écrire quand même), l'événement n'est pas perdu si le lecteur est
momentanément absent. Coût : une lecture indexée toutes les 500 ms par réplique **ayant au moins un client
connecté** (zéro lecture sinon). LISTEN/NOTIFY resterait un complément possible (réveiller le lecteur au lieu de
l'attendre) sans changer le modèle de données.

**Émission.** (A) appels explicites dans chaque service ; (B) un aspect sur les dépôts. Choix **mixte** :
- *aspect* (`EmissionParAspect`) sur les points de passage uniques : les CAS SQL `RunRepository.cas`,
  `ProductionRepository.cas` / `casTerminal` (toutes les transitions de `RunStateService`, de la réconciliation des
  orphelins et du forçage OK y passent) et `ChainRepository.bumpVersion` / `compareAndBump` (la publication et tous
  les écrans hérités bumpent déjà la version : règle de CLAUDE.md). Un futur écran qui respecte la règle émet donc
  sans rien ajouter ; `RunStateService` et ses constructeurs ne changent pas ;
- *appels explicites* là où l'état change sans CAS : `OperatorService` (maintien, libération, arrêt, relances, reprise),
  `TriggerScheduler` (création de production), `ChainController` (création, renommage, suppression).

## 5. Conception

### 5.1 Chemin d'un événement

```
transaction qui change l'état ──commit──► afterCommit (jamais avant, rien si annulée)
   └► PublicateurTempsReel.publier()      file bornée (10 000), offer() non bloquant ; pleine = perdu (métrique)
        └► thread « temps-reel-dispatch » (un seul) :
             1. complète l'événement (chaîne, production, code d'application) par lecture SQL,
             2. diffusion locale : trame JSON construite une fois, déposée dans la file de chaque session concernée,
             3. outbox : insertion groupée (une transaction par lot) pour les autres répliques.
        └► par session : file bornée (1024) + envoi par thread virtuel ; file pleine ou envoi trop long = déconnexion.
```
L'appelant (transition d'état) ne fait donc que `offer` dans une file mémoire. Aucune écriture SQL, aucun envoi réseau
sur son chemin. Hors transaction (aucune synchronisation active), l'événement part tout de suite.

### 5.2 Fan-out par outbox (migration `V12__temps_reel.sql`)

Table `realtime_event(id identité, origin, type, chain_id, production_id, run_id, status, application_code,
created_at)`, sans clé étrangère (un événement survit à la chaîne supprimée), index sur `created_at`.
- Chaque réplique a un identifiant d'instance (nom d'hôte + 4 caractères aléatoires, comme le lease).
  Elle diffuse **localement tout de suite** ce qu'elle émet, puis l'écrit dans l'outbox avec son `origin`.
- Le lecteur planifié (`scheduler.realtime.outbox-poll-ms`, 500 ms) lit `id > filigrane − recouvrement`,
  **ignore les lignes de sa propre origine** (déjà diffusées) et diffuse les autres. Le recouvrement (128 ids) et un
  ensemble « déjà vus » rattrapent une ligne dont l'identifiant a été attribué avant celui d'une ligne plus récente
  mais commité après (deux répliques qui insèrent en même temps) ; une ligne n'est jamais livrée deux fois. Les horodatages sont tronqués
  à la milliseconde (identiques sur les deux répliques).
- Au premier client connecté sur une réplique, le filigrane est posé sur le plus grand id présent (pas de rejeu de
  l'ancien). Sans client local, le lecteur ne lit rien.
- Purge : toute réplique supprime chaque minute les lignes plus vieilles que `outbox-retention-ms` (5 min).
- L'écriture de l'outbox est faite hors du chemin de l'appelant ; son échec (base indisponible) est journalisé sans
  donnée et compté (`raison="outbox"`), la diffusion locale n'en dépend pas.
- **Latence attendue** : même réplique, quelques dizaines de millisecondes après le commit ; autre réplique, au plus
  `outbox-poll-ms` + le temps du lot (soit environ 0,5 à 1 s). Dans les deux cas très en deçà des 5 s du polling.

### 5.3 Sessions, abonnements, clients lents

- `SessionTempsReel` : abonnement (ensemble d'ids de chaînes, `null` = toutes), accès (codes d'application, `*` =
  tout), échéance du jeton, file d'envoi bornée. L'envoi est sérialisé par session (un seul envoi à la fois,
  ordre conservé) et exécuté sur un thread virtuel : un client qui n'avale plus ses trames ne bloque jamais le
  thread de diffusion. Délai d'envoi borné (`send-timeout-ms`, 5 s, propriété Tomcat `BLOCKING_SEND_TIMEOUT`).
- File pleine : la session est fermée (code `4500`, constante Spring `SESSION_NOT_RELIABLE`, motif « client trop lent »), retirée du registre, comptée
  (`raison="client_lent"`). Envoi en échec ou délai dépassé : session retirée, comptée (`raison="envoi"`). Une rafale
  plus grande que la file (1024 trames déposées plus vite que le client ne les avale) déconnecte donc aussi un client
  sain ; il se reconnecte et relit tout (`HELLO`). Les autres sessions et le moteur ne sont pas touchés.
- Chaque `subscribe` **remplace** l'abonnement précédent (l'ACL reste appliquée à chaque livraison). Jusqu'à 1000 identifiants ; au-delà, le message est ignoré.
  Un message illisible, une action inconnue ou un champ invalide sont **ignorés** (pas de fermeture : un client plus
  récent peut parler un dialecte plus riche). Taille d'un message client limitée à 16 Kio.
- Nombre de sessions borné (`max-sessions`, 500) : au-delà, la poignée de main est refusée en 503.

### 5.4 Sécurité

- Sécurité désactivée (défaut homelab) : tout le monde, tout est reçu, jeton ignoré.
- Activée : le jeton est pris dans `?access_token=` par un filtre servlet placé **avant** Spring Security, qui le
  recopie dans l'en-tête `Authorization: Bearer` de la requête (un en-tête réel a priorité) et **retire** le paramètre
  de la requête vue par la suite : le jeton n'apparaît ni dans `getQueryString()`, ni dans les journaux de Spring
  (`DispatcherServlet`, `AbstractHandshakeHandler`…), ni dans `WebSocketSession.getUri()`. Seules les routes WebSocket
  et les requêtes `Upgrade: websocket` sont concernées (jamais d'`access_token` accepté sur le REST).
  La validation est donc exactement celle du REST (`JwtDecoder`, signature, `exp`, `iss`).
- ACL : à la connexion, les codes d'application accessibles sont calculés par `AppAuth.allowedAppsCodes(Authentication)`
  (même règle que le REST : admin ou `*` = tout, sinon la liste du claim `apps`). Un événement n'est livré que si le
  code d'application de sa chaîne y figure ; code inconnu (chaîne introuvable) = non livré aux sessions restreintes.
  L'ACL est appliquée **à chaque livraison**, quelles que soient les chaînes abonnées.
- Expiration : la session est fermée (`1008`, « jeton expiré ») à l'échéance du jeton (balayage chaque seconde) ;
  le client se reconnecte avec un jeton renouvelé.
- Journaux : jamais d'URL, de jeton, de nom d'utilisateur ni d'événement ; seulement l'identifiant de session et des
  compteurs. Un test capture les journaux en DEBUG et vérifie l'absence du jeton. En TRACE, Spring journalise les
  en-têtes de toute requête (dont `Authorization`, REST compris) : ne pas activer TRACE sur `org.springframework.web`
  ni DEBUG/TRACE sur `org.apache.coyote` (ligne de requête brute, avec l'URL). À documenter côté exploitation : ne pas journaliser la requête complète dans Nginx
  (`$request_uri` contient le jeton ; utiliser `$uri`).
- Origine : `scheduler.realtime.allowed-origins` (défaut `*`). Avec la sécurité activée, le jeton dans l'URL protège
  déjà contre le détournement inter-sites ; avec la sécurité désactivée l'API est ouverte de toute façon, et un
  contrôle d'origine par défaut casserait le déploiement derrière Nginx tant que `Host` n'est pas transmis.

### 5.5 Heartbeat et reverse proxy

Le serveur envoie une trame **Ping** WebSocket (niveau protocole, invisible du JavaScript, les navigateurs répondent
Pong seuls) toutes les 25 s (`heartbeat-ms`) et ferme (code `4500`, « client muet ») la session sans aucun signe de vie
(message ni Pong) depuis 3 intervalles. Aucune trame texte
supplémentaire : le contrat n'en définit pas. Nginx doit transmettre `Upgrade`/`Connection` et avoir un
`proxy_read_timeout` supérieur à 25 s (par défaut 60 s : correct, mais le runbook recommande 3600 s) : voir le runbook.

### 5.6 Métriques (Micrometer, `/actuator/prometheus`)

`scheduler_realtime_clients_connected` (jauge), `scheduler_realtime_events_emitted_total` (événements acceptés par le
publicateur), `scheduler_realtime_frames_sent_total` (trames déposées chez les clients), et
`scheduler_realtime_events_lost_total{raison}` avec `raison` = `file` (file du publicateur pleine),
`resolution` (chaîne, production ou run introuvable, ou base indisponible), `client_lent` (file de session pleine :
client trop lent, déconnecté), `envoi` (envoi en échec ou délai dépassé : client parti ou bloqué, session retirée),
`outbox` (écriture, lecture ou purge de l'outbox en échec).

## 6. Décisions prises sans arbitrage du demandeur

1. WebSocket brut, pas de STOMP (§4).
2. Outbox plutôt que LISTEN/NOTIFY (§4), migration `V12` (V10 et V11 réservées à d'autres branches : Flyway accepte
   les trous ; à l'inverse, appliquer V12 puis fusionner V10/V11 demanderait `out-of-order` : fusionner dans l'ordre).
3. Émission mixte aspect + appels explicites (§4). Pour les actions en masse (reprise, relance de production), un seul
   `PRODUCTION_UPDATED` (le client relit les runs de la production) ; un `RUN_UPDATED` par run seulement pour les
   actions sur un run précis. À la création d'une production : un seul `PRODUCTION_UPDATED` (statut `PENDING`).
4. Création, renommage et suppression d'une chaîne émettent aussi `CHAIN_UPDATED` (la liste des chaînes change).
5. Pas de trame d'erreur ni d'acquittement de `subscribe` (le contrat n'en définit pas) : messages invalides ignorés.
6. Heartbeat au niveau protocole (pas de trame texte hors contrat).
7. Origines autorisées `*` par défaut, restreignable (§5.4).
8. Pas de reprise sur incident : l'événement est un indice, le client relit en REST après chaque reconnexion
   (la trame `HELLO` sert de signal « relis tout »).
9. Le cache chaîne vers code d'application (30 s) est invalidé par tout `CHAIN_UPDATED` de la même réplique ; une
   chaîne déplacée d'application peut donc encore notifier l'ancien propriétaire pendant au plus 30 s sur l'autre
   réplique (l'événement ne porte que des identifiants).

## 7. Limites connues

- Perte possible d'indices (file pleine, base indisponible, réplique arrêtée plus de 5 minutes) : le client doit garder
  son polling lent de repli, et relire tout après chaque `HELLO`.
- Pas de garantie d'ordre entre deux répliques (les événements d'une même réplique restent ordonnés).
- Un jeton valide au moment de la connexion garde ses droits jusqu'à son échéance (pas de révocation en cours de session).
- Les modifications de job (`JobController`) ne bumpent pas la chaîne mais émettent un `CHAIN_UPDATED` pour chaque
  chaîne qui utilise le job (indice ; le client relit les jobs de ses étapes).

## 8. Tests

Client WebSocket réel (`java.net.http.WebSocket`) sur `@SpringBootTest(RANDOM_PORT)` : poignée de main sur les deux
préfixes, HELLO, ping/pong, abonnement et filtrage, messages invalides ignorés ; événements après une vraie
exécution SHELL (`Engine.fire` puis `Engine.tick`) ; aucun événement si la transaction est annulée (sentinelle
ordonnée, sans attente à l'aveugle) ; publication de conception et écran hérité ; actions opérateur ; client lent
(émetteur bloquant : file pleine, déconnexion, publicateur non ralenti) ; client abandonné ; ACL avec sécurité activée
(jeton en `access_token`, application étrangère, administrateur, jeton refusé, expiration) ; filtre de jeton (le
paramètre disparaît de la requête) ; deux contextes Spring (deux répliques) partageant la base : fan-out, pas de
doublon, ligne tardive rattrapée, purge ; outbox sur PostgreSQL embarqué.
