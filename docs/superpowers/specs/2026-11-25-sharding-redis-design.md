# Sharding du moteur Redis : N instances + coordinateur (ticket #247)

Suite de l'épopée #148 / #237. Rapport de charge : `docs/RAPPORT-CHARGE-REDIS-2026-11-24.md`.

## 1. Intention et pourquoi

Le moteur Redis (`scheduler.moteur.mode=redis`) est limité par le **thread unique de Redis** : mesuré le 2026-11-25, environ
**115 000 fins de runs par minute** à 0,87 – 0,92 cœur et ≈ 200 000 commandes/s, alors que l'application (≈ 2,7 cœurs) et
PostgreSQL (≈ 1,8 cœur) ont de la marge. Plus de CPU ne change rien (le pod n'a pas de limite CPU, les scripts Lua
s'exécutent sur le thread principal ; `io-threads` n'accélère que le réseau). Le seul levier qui change l'échelle :
**plusieurs Redis, chacun avec son thread principal**.

L'utilisateur prévoit des objets partagés entre chaînes et entre environnements (hôtes, dates, calendriers, variables,
déclencheurs, connexions) et considère les **ressources et les liens entre chaînes comme fréquents**. Le partage ne doit donc
pas supposer que ces objets restent dans un même shard.

## 2. Objectifs, non-objectifs, anti-objectifs

**Objectifs**
- Répartir les productions sur **N instances Redis**, N réglable (`scheduler.moteur.shards`), avec un gain proche de ×N tant
  que le trafic partagé reste minoritaire (cible mesurable : N = 2 ⇒ ≥ 1,7 × le plafond de N = 1, soit ≈ 200 000 fins/min,
  p95 de démarrage < 1 s).
- **N = 1 = comportement actuel**, sans régression de débit ni de latence (défaut ; un seul Redis joue shard 0 et coordinateur).
- Ressources (mutex, quotas) et liens entre chaînes **corrects quel que soit le shard** des chaînes concernées.

**Hors périmètre**
- Changer N à chaud (migration des productions) : changer N exige de **vider Redis** (comme aujourd'hui entre deux essais) ou de
  laisser le moteur se vider.
- Haute disponibilité du coordinateur ou d'un shard (un shard arrêté = ses chaînes ne progressent plus ; AOF `everysec` reste la
  durabilité). Sentinelle existe déjà pour un Redis ; elle s'applique par instance si déployée.
- Redis Cluster officiel (écarté : mêmes coordinations à écrire plus le protocole de cluster).
- Évaluation incrémentale (complément possible, autre ticket).

**Anti-objectifs (échec même si « ça marche »)**
- Un run qui démarre deux fois, ou qui garde des jetons de ressource pour toujours.
- Une chaîne cyclique qui chevauche ses occurrences ou perd l'unicité (chaîne, date, occurrence).
- Une dégradation de N = 1.

## 3. Contraintes issues du code

- `MagasinRedis` (1 334 lignes) : une connexion `redis()` + connexions dédiées au démarrage (script + `WAIT`), 40 scripts Lua
  dans `src/main/resources/redis/`. Un script n'est atomique que sur **une** instance : aucune clé d'un autre shard.
- Clés par production : `app0000:{p<prod>}:prod|runs|run:<id>|attendants`. Clés **globales** : files prêtes par type
  (`pret:<type>`), `aEvaluer`, `actives`, `echeances`, `echeances:runs`, `instances`, `enCours:<instance>`, `prises`,
  `archive`, `evenements` (flux temps réel), `runProd` (run → production), `aConclure`, verrous, compteur K8S, ressources
  (`ressource:<id>`, `ressourcesActives`, `seq:jeton`, files d'attente), files d'agents. Par chaîne : `chaine:<id>:actives`,
  dernière occurrence (chaîne, date), `dependantes:<chaîne>:<date>` (barrière des liens).
- `reserver-ressources.lua` et `liberer-ressources.lua` lisent le hash du run **et** les clés de ressources dans le même script :
  à scinder en deux étapes.
- Les identifiants viennent de blocs de séquences (`BlocsIdentifiants`, migration V48) : un run ne connaît aujourd'hui sa
  production que par l'index global `runProd`.
- Les productions et runs de la même chaîne doivent rester ensemble (unicité, non-chevauchement, `actives` de la chaîne).

## 4. Approches envisagées

- **A. Répartition par chaîne + Redis coordinateur pour le partagé** — **retenue par l'utilisateur**.
- B. Répartition par environnement : liens et ressources d'un même environnement locaux, mais les objets globaux exigent quand
  même un coordinateur, et la répartition est grossière (6 gros environnements dans le jeu de test).
- C. Redis Cluster officiel : mêmes coordinations, protocole en plus.
- D. Un seul Redis avec moins de commandes par fin (évaluation incrémentale) : +30 à 50 % au mieux, complément possible.

## 5. Conception (approche A)

### 5.1 Répartition
- `shard(chaîne) = hash(chaineId) mod N` (hash stable ; défaut `splitmix64`, comme l'étalement cyclique).
- **Le shard est dans l'identifiant** : `shard(id) = id mod N` pour les productions **et** les runs. Les identifiants sont
  alloués dans le bon résidu (un run prend le shard de sa production). Aucune table de localisation : `runProd` et
  `localiserRun` deviennent un calcul. Exigence : stable, sans collision, sans coordination entre répliques (comme les blocs
  actuels).
- Changer N change le résidu des anciens identifiants : d'où le « vider Redis ».

### 5.2 Ce qui est local à un shard (tout ce qui existe aujourd'hui)
Productions, runs, files prêtes, évaluation, `aEvaluer`, `actives`, échéances, `enCours`, `prises`, archivage, flux
d'événements temps réel, unicité et dernière occurrence (chaîne, date), `actives` de la chaîne, attendants des sous-chaînes,
verrous d'entretien (un balayage d'orphelins par shard). Les scripts existants **ne changent pas** (chacun tourne sur le shard
de la production ou de l'instance qu'il concerne).

### 5.3 Ce que gère le coordinateur
Un Redis désigné (`scheduler.moteur.redis-coordinateur`, défaut = shard 0) :
- **Jetons de ressources** : `ressource:<id>`, `ressourcesActives`, `seq:jeton`, files d'attente, index `jetons:<run>` (nouveau,
  pour l'idempotence et la libération).
- Compteur global K8S (limite `k8s.max-concurrent`) : **choix du concepteur** : limite divisée par N par shard (arrondie
  vers le haut), sans coordination ; l'implémenteur peut préférer le coordinateur.
- Le coordinateur est configurable : par défaut le shard 0, mais **une instance dédiée** est possible (`redis-coordinateur`) ; le plan
  de mesure (§6) l'évalue.

### 5.3 bis Définition des ressources : déjà partagée par PostgreSQL (vérifié dans le code)
Capacité, quantité et TTL d'une ressource **ne sont pas stockés dans Redis** : l'appelant les lit dans PostgreSQL et les passe à
chaque script (`BesoinRessource(ressourceId, nom, quantite, capacite, ttlSecondes)` ; voir `reserver-ressources.lua`). Tous les
shards et toutes les répliques voient donc la même définition, et une modification par l'API ou par un mécanisme interne s'applique
partout dès la fin de la validité du cache de configuration, sans rien copier sur les N Redis. **Aucune réplication de
définition n'est à construire** (la demande de l'utilisateur est satisfaite par construction). Ce que Redis stocke par ressource,
ce sont uniquement les **compteurs d'utilisation** (`ressource:<id>` : `u` et un champ par détenteur) : un MUTEX dont les
compteurs seraient copiés sur deux shards laisserait deux détenteurs en même temps, donc ils restent à un seul endroit, le
coordinateur (option 1 retenue par l'utilisateur ; répartir les compteurs par id de ressource reste une évolution possible).

### 5.4 Ressources : réservation en deux étapes
1. Sur le coordinateur, un script atomique `reserver` (tout ou rien, par id de ressource croissant, idempotent par
   `(run, tentative)`) prend les jetons et écrit `jetons:<run>`.
2. Sur le shard du run, le script existant marque le run (« ressources réservées ») et le fait passer `PENDING`.
La libération (`terminer.lua` répond 2) appelle `liberer` sur le coordinateur (idempotent). **Récupération** : le balayage
existant (jetons d'un run inactif, TTL) lit le propriétaire dans `jetons:<run>` et interroge le shard du run (déduit de
l'identifiant) ; un run mort ou terminé libère ses jetons. Une panne entre les étapes 1 et 2 laisse au pire des jetons
réservés jusqu'au prochain balayage, jamais un run démarré sans jetons.

### 5.4 bis Attente d'une ressource et reprise des jetons (choix du concepteur, issus de la relecture)
- **Pas de file d'attente sur le coordinateur.** Un run qui ne peut pas réserver reste `PENDING` avec `attenteRessource=<id>`
  **sur son propre shard** (hash du run + ensemble `aReserver` du shard) : un seul endroit, donc aucune écriture partagée
  entre deux instances et aucun run orphelin possible. Le coordinateur ne tient que les compteurs de jetons et `jetons:<run>`.
- **Réveil** : quand des jetons sont libérés, le coordinateur incrémente une version `ressourcesLiberees` (et note les
  ressources concernées). La boucle de chaque shard lit cette version (une commande par cycle) et ré-essaie ses runs en attente
  de ces ressources. L'ordre d'équité (`scorePret`) est respecté **dans chaque shard**, pas entre shards (accepté : dans une
  même ressource, deux shards peuvent se doubler à quelques millisecondes près).
- **Reprise par TTL d'un run vivant non pris** (`balayer-ressource`) : toujours **dans cet ordre** — (1) sur le shard du run,
  script conditionnel et atomique : si le run est `PENDING`, sa réservation a dépassé le TTL et il n'est pas dans `prises`, le
  retirer de `pret:<type>` et le marquer « jetons à rendre » ; (2) sur le coordinateur, `liberer` (idempotent) ; (3) sur le
  shard, le remettre dans `aReserver`. Une interruption après (1) laisse des jetons retenus jusqu'au passage suivant du
  balayage, qui reprend à l'étape (2) grâce au marqueur : jamais un run démarré sans jetons (un `prendre` ne voit plus le run
  dans la file après l'étape 1).

### 5.5 Liens entre chaînes (barrière) : relais sortant
Aujourd'hui `cloturer.lua` réinscrit dans `aEvaluer` les productions qui attendent la chaîne (`dependantes:<chaîne>:<date>`),
dans la même instance. Avec les shards :
- La production B (shard S_B) qui attend la chaîne A (shard S_A) s'inscrit dans `dependantes:<A>:<date>` **sur S_A**
  (membre = identifiant de B, qui porte S_B).
- À la clôture de A, `cloturer.lua` (sur S_A) ajoute ces membres à un ensemble local `aNotifier` (atomique avec la clôture).
- Une boucle de relais par shard livre chaque notification à S_B (`ZADD aEvaluer`, idempotent) puis la retire :
  **au moins une fois**, jamais perdue. Si S_B = S_A, le chemin local actuel est utilisé.
- La lecture du statut de A par B (barrière) se fait sur S_A par identifiant de chaîne → shard.

### 5.6 Sous-chaînes
Aucun coordinateur : le parent (run, id porteur de son shard) s'inscrit comme attendant sur le shard de la fille ; la clôture de
la fille conclut le parent par `GardeRedis`, qui route vers le shard du parent. S'appuie sur le correctif #245 (fille absente).

### 5.7 Agents
Phase ultérieure du plan : file prête `AGENT` **par shard**, files et ensembles « en cours » par agent par shard ; la remise
parcourt les shards. Tant que non fait, `shards > 1` refuse le démarrage si des jobs AGENT existent (message explicite).

### 5.8 Boucles du moteur et Java
- `MagasinRedis` devient une façade routant par identifiant (`shard = id mod N`) ou par chaîne, avec une connexion
  (et ses connexions dédiées au `WAIT`) par shard. Les opérations globales (prendre, évaluer, échéances, archivage, relais
  temps réel, entretien) s'exécutent **par shard**.
- `BoucleMoteur` : boucles de prise et d'évaluation **par shard** (`moteur-redis-<shard>-prise-<k>`), `FileDeFins` regroupe
  les fins par shard, l'archiveur et le relais temps réel lisent tous les shards.
- Configuration : `scheduler.moteur.redis-hotes` (liste `hôte:port`, N entrées) ou `redis-sentinelles` par shard ;
  `scheduler.moteur.shards` déduit de la liste. N = 1 : réglages actuels inchangés (compatibilité).

### 5.9 Infrastructure et observabilité
- StatefulSet `redis-moteur` à N réplicas (`redis-moteur-0`, `-1`), un exporter par pod, scrape Prometheus des deux ;
  `k8s/` et le déploiement mis à jour (le mode `redis` et les réglages actuellement posés par `kubectl set env` entrent dans le
  manifeste dans le même lot).
- Tableau Grafana : CPU et commandes de Redis par instance (`instance`) en plus de la vue d'ensemble.

## 6. Tests et mesure
- Contrat `ContratMagasinExecutions` rejoué à N = 1 **et** N = 2 (deux bases du Redis de test, 15 et 14), plus tests de
  routage par identifiant, de la réservation de ressources en deux étapes (échec entre les étapes, rejeu), du relais de barrière
  (au moins une fois, idempotent) et de la conclusion de sous-chaînes entre shards.
- Mesure sur le cluster : N = 1 (base), puis N = 2 : débit, p95, CPU de chaque Redis, CPU de l'application et de PostgreSQL
  (≈ ×1,8 à ×2 attendu ; au-delà l'application, ≈ 5 cœurs à 200 000, devient le facteur limitant).

## 7. Décomposition proposée (lots)
1. Façade de shards + identifiants porteurs du shard, N = 1 équivalent (suite verte).
2. Boucles par shard (prise, évaluation, entretien, fins, archivage, relais temps réel).
3. Coordinateur : ressources en deux étapes, quota K8S.
4. Barrière des liens par relais sortant.
5. Agents par shard.
6. Infrastructure N = 2, tableau de bord, mesure.

## 8. Risques
- Courses inter-shards (barrière, réservation) : chaque échange est idempotent et rejouable ; couvrir par tests d'interruption.
- Le coordinateur peut devenir le goulot si presque tous les runs prennent une ressource (alors : le répartir par id de ressource,
  hors périmètre ici).
- Un shard arrêté arrête ses chaînes ; les productions des autres shards continuent.
- Répartition inégale si peu de chaînes très actives (hash stable : à vérifier par la mesure, comptage de productions par shard).

## 9. Laissé à l'implémenteur
Hash exact, forme de l'allocation d'identifiants par résidu, nom des nouvelles clés, découpage des scripts de ressources,
choix pour le quota K8S (§5.3), détail de la boucle de relais, ordre exact des commits dans chaque lot.
