# Moteur d'exécution sur Redis : état des runs dans Redis, travail réparti entre répliques (#148)

Statut : conception, à valider. Tickets : #148 (moteur événementiel sur Redis), #149 (répartition entre répliques, remplacé par ce document).

## 1. Intention

Aujourd'hui, un seul pod fait avancer tous les runs : celui qui détient le lease `engine-tick`. L'autre réplique attend. À 200 000 jobs, le moteur tient environ 560 fins de runs par seconde avec un SLA de démarrage de 100 % (p99 233 ms). Mais il est **limité par ses allers-retours SQL**, environ 15 requêtes par run, et par le CPU d'un seul pod. Les mesures du 2026-11-23 :
- app et postgres sur deux nœuds = SLA 95 % ;
- leader sur un nœud de 3 cœurs = SLA 54 % ;
- environ 3 ms de CPU applicatif par job.

L'utilisateur veut **plus de débit**, avec plusieurs répliques actives en même temps. Redis sera répliqué 3 fois, sur des sites différents, et le logiciel doit être conçu pour cette topologie. **Tout l'état d'exécution vit dans Redis. PostgreSQL est allégé** : il ne garde que la configuration, l'historique et les statistiques.

## 2. Objectifs, non-objectifs, anti-objectifs

**Objectifs**
- O1. N répliques (2 au départ) font avancer les runs en même temps. Le travail est réparti par des files Redis (Streams, groupes de consommateurs), sans propriétaire fixe.
- O2. L'état des productions et des runs **non archivés** fait foi dans Redis : statut, tentative, dates, instance, motif d'attente, jetons de ressources, lancement d'agent.
- O3. PostgreSQL ne reçoit plus que :
  - la configuration (inchangée) ;
  - l'**archive** des productions terminées et de leurs runs, en une écriture par run (un `INSERT` final, plus de `INSERT` suivi de 3 à 4 `UPDATE`), par lots, en asynchrone ;
  - les cumuls `run_stat_*` et l'audit.
- O4. SLA de démarrage inchangé : 1 s, objectif 100 %. Le débit n'est plus plafonné par postgres. Il devient proportionnel au nombre de répliques, jusqu'aux limites de Redis.
- O5. Pas de double exécution en fonctionnement normal : un run n'est lancé que si sa transition `PENDING → RUNNING` est **acquittée par au moins une réplique Redis** (`WAIT`), avec `min-replicas-to-write 1`. **Risque résiduel accepté (décision de l'utilisateur)** : Redis/Sentinel n'est pas un système à consensus. Un maître isolé puis remplacé peut perdre un démarrage déjà acquitté, et le run est alors relancé. Ce cas est documenté dans le RUNBOOK et compté par une métrique (runs relancés après bascule). Aucun registre à consensus (postgres, etcd) n'est ajouté au démarrage.

**Non-objectifs**
- Le déploiement de Redis répliqué sur 3 sites : c'est un chantier d'infra séparé. Le logiciel doit le supporter, il ne le déploie pas.
- La réécriture des exécuteurs (SHELL, HTTP, K8S…). Ils gardent leur contrat ; seul leur point de fin (`RunStateService`) change d'implémentation.
- Le partage de la création des productions entre répliques. La création reste à un seul porteur de lease, car elle n'est pas le goulot. Elle écrit dans Redis.
- Un mode de secours sur postgres. Redis indisponible = moteur en pause (voir §5.10).

**Anti-objectifs**, qui feraient de la réalisation un échec même si elle fonctionne :
- A1. Une double exécution d'un job après la mort d'une réplique applicative, ou en dehors du cas résiduel de bascule Redis décrit en O5.
- A2. Un résultat de run perdu sans trace : une fin confirmée par l'exécuteur doit être visible, ou rejouée.
- A3. Un secret dans Redis : valeur de variable secrète, mot de passe de connexion, `taskPayload` rendu. Redis ne porte que des identifiants et des états.
- A4. Deux vérités pour un même run actif. Un run est soit actif (Redis fait foi), soit archivé (postgres fait foi), jamais les deux.
- A5. Un changement du contrat temps réel (`RUN_UPDATED`, etc.) ou des routes REST vues par le front.

## 3. Contraintes

- Toutes les règles de `CLAUDE.md` restent vraies dans leur intention :
  - transitions atomiques et conditionnées : le CAS devient un script Lua ;
  - fencing ;
  - jamais de secret persisté ;
  - temps réel après validation de l'écriture ;
  - audit sans secret ;
  - ordre de verrous pour la configuration, qui reste dans postgres.
- **Tests sans serveur Redis** : la machine de développement et la CI (Kaniko, `mvn test` dans le Dockerfile) n'ont ni Docker ni Redis. Le moteur dépend donc d'une **interface de magasin** avec deux implémentations :
  - Redis (production) ;
  - mémoire (tests, mêmes sémantiques atomiques : un verrou par clé de hachage, voir §5.1).

  La conformité des deux implémentations est vérifiée par une même suite de tests de contrat. La suite tourne sur la mémoire en CI, et contre un Redis réel sur demande (propriété de test).
- Topologie : Redis répliqué, 1 maître et 2 réplicas sur 3 sites, avec Sentinel. Ce n'est **pas** Redis Cluster : un script peut toucher à la fois les clés d'une production et les clés globales (flux d'événements, index, unicité). Décision prise au lot 1 : la réplication demandée sert la disponibilité, pas le partitionnement. Le hash tag `{p<id>}` est gardé sur les clés de production pour faciliter un éventuel passage à Cluster, sans le garantir.
- Le client Lettuce est déjà présent (relais temps réel, `CanalLettuce`). On le réutilise.

## 4. Approches considérées

1. **Partage par environnement** : chaque réplique possède des environnements, avec un lease par part. Changement limité et équilibrage grossier. Écartée : l'utilisateur veut une répartition sans propriétaire fixe.
2. **Partage par production**. Écartée : barrières de liens et ressources partagées entre répliques.
3. **File partagée dans Redis** : les répliques prennent le travail prêt. **Retenue.** Deux variantes :
   - (a) postgres reste la référence et Redis ne fait que distribuer. Simple, mais le plafond reste postgres ;
   - (b) **Redis est la référence de l'état d'exécution**, postgres archive. **Retenue par l'utilisateur.**

   Dans un premier temps, une écriture synchrone dans postgres au démarrage avait été proposée. Elle a été abandonnée : Redis répliqué sur 3 sites porte la garantie, via `WAIT`.

## 5. Conception

### 5.1 Modèle de données Redis

Toutes les clés d'une production partagent le hash tag `{p<id>}` : les scripts sur une production restent atomiques en mode Cluster. Préfixe `app0000:`.

| Clé | Type | Contenu |
|---|---|---|
| `app0000:{p<id>}:prod` | hash | `chaine`, `date`, `occurrence`, `statut`, `creeeLe`, `prevueLe`, `debut`, `fin`, `enErreur`, `messageErreur`, `parentRun`, `versionChaine`, `epoch` |
| `app0000:{p<id>}:run:<runId>` | hash | `etape`, `job`, `type`, `statut`, `tentative`, `debut`, `fin`, `finEnregistree`, `prochainEssai`, `code`, `instance`, `jeton` (claim), `motif`, `retardMs`, `sauteParOperateur`, `force`, `lancementId`, `agent`, `remisLe`, `recuLe`, `details` (tronqué, masqué), `sortie` (référence, jamais le contenu brut) |
| `app0000:{p<id>}:runs` | set | ids des runs de la production |
| `app0000:{p<id>}:attente` | hash | run → nombre de prérequis non terminés (évaluation incrémentale) |
| `app0000:actives` | zset | productions actives (score = date prévue), pour les listes et la reprise |
| `app0000:pret:<type>` | zset | runs prêts à démarrer, score = priorité puis ancienneté (le plus prioritaire, puis le plus ancien, sort en premier) |
| `app0000:attenteRessource:<ressource>` | zset | runs prêts bloqués par une ressource, réévalués à chaque libération |
| `app0000:echeances` | zset | réveils datés (score = instant) : retries (`prochainEssai`), timeouts FILE_WATCH et K8S, délai global, dépassements de durée, orphelins à réconcilier |
| `app0000:idx:env:<code>:<statut>`, `app0000:idx:chaine:<id>:<statut>` | zset | index des runs et productions actifs pour les lectures exactes (§5.7), tenus à jour par les mêmes scripts |
| `app0000:evenements` | stream | fins et changements à propager (groupe `moteur`) |
| `app0000:archive` | stream | productions terminées à archiver (groupe `archiveur`) |
| `app0000:ressource:<id>` | hash | capacité, jetons pris par run (acquisition tout ou rien par script) |
| `app0000:instance:<nom>` | chaîne avec TTL | vie d'une réplique (battement) |
| `app0000:seq:run`, `app0000:seq:production` | compteurs | identifiants (voir §5.9) |

Le DAG d'une chaîne (étapes, liens, conditions, portes, propagation d'erreur) **n'est pas copié dans Redis**. Chaque réplique le garde en cache mémoire, indexé par (chaîne, version), et le relit depuis postgres quand la version change. `versionChaine` est figé sur la production à sa création.

### 5.2 Transitions

Chaque transition est un **script Lua** sur les clés d'une seule production. Il vérifie le statut attendu (CAS), écrit les champs, ajoute l'événement à `app0000:evenements`, et met à jour `attente` et `prod` si besoin. Il renvoie 0 si le CAS est perdu, comme `RunRepository.cas` aujourd'hui.

`RunStateService` garde son API publique (`markRunningLot`, `markTerminal`, `terminerLot`, `echouer`, `casRunLot`, `referencerSiRunning`…). Seule son implémentation passe au magasin Redis. Exécuteurs, agents et opérateurs l'appellent comme avant.

### 5.3 Répartition du travail et garantie de non double exécution

- Un run devient prêt quand son compteur `attente` tombe à 0 et que les conditions sont satisfaites. Le script le passe `PENDING` et l'ajoute à `app0000:pret:<type>`.
- Temporisations : les retries, les timeouts, le délai global, les dépassements et la réconciliation des orphelins sont des entrées de `app0000:echeances`. N'importe quelle réplique les traite. Chaque échéance est retirée par un script (`ZREM` conditionnel) avant d'être traitée, ce qui garantit qu'une seule réplique la prend.
- Chaque réplique retire des runs des zsets de prêts par un **script de prise**. Le script ne retire un run que si une place est disponible : places d'exécution du type sur cette réplique, compteur global K8S, jetons de ressource. Sans place, le run reste dans la file. S'il est bloqué par une ressource, il passe dans `attenteRessource:<id>`. Les priorités sont donc respectées sans relire ni remettre en file. Le lancement se fait en 4 étapes :
  1. script `PENDING → RUNNING` qui pose `instance` et `jeton` (claim) ;
  2. `WAIT 1 <délai>` : au moins une réplique Redis a reçu l'écriture ;
  3. lancement de l'exécuteur ;
  4. retrait de la marque de prise (la prise elle-même est le champ `jeton` du run).
- **Si `WAIT` n'est pas acquitté dans le délai, rien n'est lancé.** Le run est remis `PENDING` par script. Si cette remise échoue aussi, il reste `RUNNING` sans exécution, et la reprise des orphelins (§5.8) le traite.
- Garde de lancement des exécuteurs (`tentativeLancable`) : lecture du hash du run, en un `HMGET`.
- Places d'exécution, priorités, limite K8S : le consommateur ne lit que ce qu'il peut lancer. La limite globale K8S devient un compteur Redis atomique.

### 5.4 Fins et avancement

Une fin (exécuteur, poll, agent `FINI`, watch K8S) appelle le script de fin. Celui-ci :
1. passe le run à `DONE_OK` ou `DONE_KO`, ou planifie un nouvel essai ;
2. décrémente `attente` des successeurs selon les conditions (`ON_SUCCESS`, `ON_FAILURE`, `ALWAYS`, portes), à partir du DAG transmis par l'appelant (le script ne lit pas postgres) ;
3. ajoute les runs devenus prêts à la file de prêts.

Il n'y a plus de passe d'avancement qui relit des productions entières. Le réveil, le filet et `aRelire` disparaissent au profit de l'événement.

La clôture d'une production (tous ses runs terminés) est faite par le même script. Il ajoute la production au stream `archive`. Barrières de liens entre applications : la clôture d'une production source réévalue les productions dépendantes de la même date (§5.6).

### 5.5 Création des productions

`TriggerScheduler` (porteur du lease de création, inchangé) crée la production et ses runs dans Redis, en un script ou un `MULTI` par production. Il n'écrit plus dans postgres.

`last_fired_at` reste dans postgres : c'est de la configuration, une écriture seulement quand un créneau est traité.

L'unicité (chaîne, date, occurrence) est garantie par une clé Redis `app0000:unique:<chaine>:<date>:<occurrence>`, posée avec `SET NX` et gardée pendant toute la durée de rétention. Si la clé n'existe pas, l'archive postgres est aussi consultée (contrainte unique conservée). C'est la règle d'idempotence de CRON, MANUAL et WEBHOOK.

Suppression d'une application ou d'un job : le refus 409 (un run désigne le job) consulte l'archive postgres **et** les runs actifs dans Redis (index par job).

### 5.6 Liens, sous-chaînes, portes, erreurs d'application, ressources

- **Liens entre applications** : ils restent dans le même environnement. La production dépendante attend dans Redis (`statut=PENDING` avec le motif « barrière »). La clôture d'une source réévalue les dépendantes, retrouvées par l'index `app0000:dependantes:<chaine>:<date>`.
- **Sous-chaînes** : la production fille est créée dans Redis, et le lien `parentRun` est un champ. La fin de la fille conclut le run parent par script, sans poll.
- **Portes et erreurs d'application** : elles sont évaluées dans le script de fin du dernier prérequis.
- **Ressources MUTEX et QUOTA** : jetons dans `app0000:ressource:<id>`, acquis tout ou rien par script. L'ordre de verrouillage des ressources n'est plus nécessaire, car le script est atomique.

  Les clés de ressource n'ont pas le hash tag de la production. En mode Cluster, l'acquisition se fait donc en **deux scripts** : réserver les jetons, puis faire la transition du run, avec compensation si la seconde échoue. Une ressource porte la liste de ses détenteurs, et la TTL actuelle des réservations est conservée.

### 5.7 Opérateurs, API et temps réel

- **Actions** (forcer OK, sauter, abort, hold, reprise, relancer tout) : ce sont des scripts sur le run ou la production dans Redis.
  - Une reprise d'une production **déjà archivée** la recharge depuis postgres dans Redis : statut actif et nouvelle `epoch`. La ligne postgres est marquée « réactivée », et la future archive la remplacera.
  - L'audit reste dans postgres.
- **Lectures exactes (décision de l'utilisateur)** : une façade `LecteurExecutions` répond aux contrôleurs (productions, runs, page Runs avec filtres, tri et pagination, compteurs d'exploitation, planning, durée prévue, SLA, alertes, métriques de parallélisme). Elle lit les actifs dans Redis grâce aux index `idx:*` (§5.1) et les archivés dans postgres, puis fusionne. Aucune lecture n'est approximative ni en retard. Les routes et le format JSON ne changent pas (A5).
- **Temps réel** : `RUN_UPDATED` et `PRODUCTION_UPDATED` sont émis à partir du stream `evenements`, après l'écriture Redis. L'outbox postgres (`realtime_event`) et la résolution de contexte par SQL disparaissent : le contexte (chaîne, environnement) est dans l'événement.

### 5.8 Morts de réplique et orphelins

- Une réplique entretient `app0000:instance:<nom>` (TTL de quelques secondes).
- Un run pris (`jeton` posé) mais non lancé par une réplique morte est remis dans sa file de prêts par le balayage décrit ci-dessous.
- Un run `RUNNING` dont l'instance est morte suit les règles actuelles :
  - SHELL et assimilés : orphelin réconcilié en `DONE_KO` après le délai ;
  - AGENT : attente sans fin ;
  - K8S : poll du Job.

  La reprise est faite par un balayage périodique de l'index des runs `RUNNING` par instance (`app0000:enCours:<instance>`), sur n'importe quelle réplique, en exclusion par un verrou Redis court.

### 5.9 Identifiants et archivage

- Les ids de run et de production restent des `bigint`, cohérents avec postgres et le front. Ils viennent de **blocs pris dans les séquences postgres** : une réplique réserve 10 000 ids d'un coup (`select nextval` × N, ou une séquence avec `INCREMENT 10000`), sans aller-retour par run.
- **Archiveur** (groupe `archiveur`, n'importe quelle réplique) :
  1. il lit `app0000:archive` ;
  2. il insère la production et ses runs terminés dans postgres par lots, `INSERT` avec l'état final (et `ON CONFLICT` pour être idempotent) ;
  3. il alimente `run_stat_*` avec les mêmes données, sans relire postgres ;
  4. il supprime les clés Redis de la production après le commit, puis `XACK`.

  Un retard d'archivage ne bloque pas le moteur : la production reste lisible dans Redis.
- **La purge de rétention reste dans postgres**, sur l'archive.

### 5.10 Redis indisponible ou perdu

**Perte totale des données Redis** (les 3 sites, ou des données corrompues) : **acceptée (décision de l'utilisateur)**. Les productions actives sont perdues. Les déclencheurs recréent les créneaux suivants, et l'archive postgres reste intacte. La protection repose sur la réplication, sur l'AOF et sur des sauvegardes RDB régulières de Redis. Aucune copie de l'état actif n'est faite dans postgres.

**Indisponibilité :**


- Le moteur se met **en pause** : plus de lancement, plus de création. Il réessaie la connexion et lève une alerte (métrique et notification).
- Les jobs déjà lancés continuent. Leurs fins sont **gardées en mémoire, bornées**, et rejouées à la reconnexion (scripts idempotents par tentative). Au-delà de la borne, l'exécuteur attend.
- Bascule Sentinel : le client suit le nouveau maître. Une écriture non répliquée avant la bascule peut être perdue. C'est pourquoi le lancement exige `WAIT` (A1). Une fin perdue de cette façon est reconstatée par le poll ou réconciliée comme orphelin (A2).

### 5.11 Configuration et infra requises

- Propriétés `scheduler.moteur.*` :
  - hôte ou sentinelles, base, mot de passe par variable d'environnement (secret jamais dans le dépôt) ;
  - `wait-replicas` (1), `wait-ms` ;
  - tailles de lots d'archivage ;
  - TTL d'instance.

  Chaque propriété est écrite à la fois dans `application.properties` et dans `SchedulerProperties`.
- Redis 7.2 ou plus, image à version fixe (pas `bitnami/redis:latest`, dont les images publiques ne sont plus maintenues).
  - AOF `appendfsync everysec` ;
  - `min-replicas-to-write 1` ;
  - mémoire dimensionnée : environ 150 000 runs actifs × ~1 Ko, soit environ 150 Mo, plus les streams.
  - Aujourd'hui, le Redis du cluster est limité à 500m de CPU et 512 Mio de mémoire : à relever.

### 5.12 Bascule

1. Un drapeau `scheduler.moteur.mode=postgres|redis` permet de livrer par étapes et de tester les deux moteurs. Le mode `postgres` reste le défaut des tests existants jusqu'à la suppression de l'ancien moteur. Le moteur Redis a sa propre suite de tests de contrat (magasin mémoire en CI, Redis réel sur demande) et ses propres tests de bout en bout.
2. Au passage à `redis`, un chargeur copie les productions actives de postgres vers Redis, en une fois, réplique de création arrêtée. Les ids sont conservés. Le chargeur fonctionne **dans les deux sens** : un retour arrière en mode `postgres` recopie les actifs de Redis vers postgres, moteur en pause.
3. Le moteur postgres (passes, réveil, filet, `LecteurDesRuns`…) est supprimé une fois le moteur Redis validé en production à 200 000 jobs.

## 6. Laissé au réalisateur

- Découpage en lots de livraison et ordre :
  - magasin et contrat d'abord ;
  - puis transitions, création, archivage, lectures, temps réel, opérateurs, agents, ressources ;
  - enfin la bascule.
- Détail des scripts Lua et de leurs codes de retour, choix de structure (hash ou JSON) dans les limites du §5.1.
- Dimensionnement des lots, délais de `WAIT` et de `XAUTOCLAIM`, taille des blocs d'ids.
- Organisation des tests de contrat entre le magasin mémoire et Redis.
