# Sharding du moteur Redis (N instances + coordinateur) — plan de réalisation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** répartir les productions du moteur Redis sur N instances Redis (N réglable, N = 1 = comportement actuel) avec un coordinateur pour les compteurs de ressources et un relais pour la barrière des liens, afin de dépasser ≈ 115 000 fins/min.

**Architecture:** une façade `MagasinShards implements MagasinExecutions` route chaque appel vers l'un des N `MagasinRedis` (un par instance Redis, inchangés) d'après l'identifiant (`id mod N`, le shard est porté par l'identifiant des productions et des runs) ou la chaîne (`hash(chaîne) mod N`) ; les opérations globales (files prêtes, évaluation, échéances, archivage, flux temps réel) sont faites par shard par des boucles dédiées. Les compteurs de ressources vivent sur le coordinateur ; la barrière des liens passe par un relais sortant au moins une fois.

**Tech Stack:** Java 21, Spring Boot 3.4, Lettuce, scripts Lua (`src/main/resources/redis/`), JUnit 5 + Redis de test (`-Dtest.redis.url=redis://localhost:16388/15`, `-Dsurefire.forkCount=1`).

**Spec:** `docs/superpowers/specs/2026-11-25-sharding-redis-design.md` (ticket #247). Lire la spec avant chaque tâche.

## Global Constraints

- N = 1 reste le défaut et **ne change ni débit ni comportement** (les tests existants passent sans modification).
- `shard(id) = id mod N` pour les productions **et** les runs ; `shard(chaîne) = splitmix64(chaineId) mod N` (même fonction que `TriggerScheduler.decalageCyclique`, `floorMod`).
- Aucun script Lua ne touche une clé d'un autre shard ; les scripts existants ne changent pas, sauf la scission des ressources (tâche 6) et `cloturer.lua` (tâche 7).
- Changer N exige de vider Redis : chaque instance mémorise `app0000:shards` et le démarrage **refuse** une valeur différente.
- Réglage = champ de `SchedulerProperties` + ligne commentée dans `application.properties`, mêmes valeurs (`ConfigurationParDefautTest`). Documentation et messages en français. Pas de `@Value`.
- Tout travail sur la branche `feat/247-sharding-redis` ; commits `Refs #247`.
- Tests : `mvn test -Dtest=<Classe> -Dsurefire.forkCount=1 -Dtest.redis.url=redis://localhost:16388/15` ; le Redis de test partage les bases 15 (shard 0) et 14 (shard 1).

## Review Focus

1. Run tué entre la réservation des jetons (coordinateur) et son marquage (shard) : jetons rendus par le balayage, jamais un run démarré sans jetons (tâche 6).
2. Démarrage avec N différent de celui des données (ou un shard injoignable) : refus explicite, jamais un repli silencieux sur N = 1 (tâche 3).
3. Notification de barrière livrée deux fois ou après redémarrage : sans effet en double (tâche 7).
4. Sous-chaîne dont la fille est sur un autre shard que le parent, y compris fille déjà purgée (tâche 4, s'appuie sur #245).
5. Production créée pour une chaîne dont le shard diffère de celui du dernier identifiant alloué : identifiant dans le bon résidu, aucune collision entre répliques (tâche 2).

---

### Task 1: ShardRouter

**Files:**
- Create: `src/main/java/com/homelab/app/execution/shard/ShardRouter.java`
- Test: `src/test/java/com/homelab/app/execution/shard/ShardRouterTest.java`

**Interfaces:**
- Produces: `public final class ShardRouter` : `ShardRouter(int shards)` (lève `IllegalArgumentException` si < 1) ; `int shards()` ; `int shardDeChaine(long chaineId)` ; `int shardDe(long id)` (`floorMod(id, shards)`) ; `boolean unSeulShard()`.

- [ ] **Step 1: Test** `shardDeRetrouveLeResidu` (`new ShardRouter(3).shardDe(10L) == 1`), `unSeulShardRenvoieToujoursZero` (N=1, chaînes et ids quelconques → 0), `chainesReparties` (2 000 identifiants de chaînes consécutifs, N=2 : chaque shard reçoit entre 40 % et 60 %), `stableEntreAppels`, `refuseZeroShard`.
- [ ] **Step 2:** lancer le test, constater l'échec de compilation.
- [ ] **Step 3:** implémenter avec splitmix64 + `Math.floorMod`.
- [ ] **Step 4:** test vert. **Step 5:** commit `feat(shards): routeur de shards`.

### Task 2: Identifiants porteurs du shard

**Files:**
- Modify: `src/main/java/com/homelab/app/execution/BlocsIdentifiants.java`, `src/main/java/com/homelab/app/scheduler/creation/RegistreProductionsRedis.java`, `src/main/java/com/homelab/app/execution/moteur/OperateursRedis.java`
- Test: `src/test/java/com/homelab/app/execution/BlocsIdentifiantsTest.java`

**Interfaces:**
- Consumes: `ShardRouter` (tâche 1).
- Produces: `long BlocsIdentifiants.prochainRun(int shard, int shards)` et `long prochaineProduction(int shard, int shards)` : résultat ≡ `shard` modulo `shards`, jamais deux fois le même, bloc de `TAILLE_BLOC` réservé par `nextval` **par couple (shard, type)**. Les méthodes sans argument restent (= shard 0 sur 1).

- [ ] **Step 1: Tests** (`JdbcTemplate` simulé renvoyant des débuts de bloc croissants) : `chaqueIdentifiantAppartientAuShard` (N=3, shard 2, 25 000 appels), `aucunDoublonSurPlusieursBlocs`, `deuxShardsNePartagentPasUnIdentifiant`, `sansArgumentResteCompatible`.
- [ ] **Step 2:** échec. **Step 3:** une `Source` par (shard, type) ; dans un bloc `[debut, debut+TAILLE)`, ne rendre que les nombres de résidu `shard` (premier = plus petit ≥ début de ce résidu, pas de N).
- [ ] **Step 4:** `RegistreProductionsRedis` alloue l'id de production avec `router.shardDeChaine(chaineId)` ; ses runs et ceux de `OperateursRedis` avec `router.shardDe(idProduction)` (le routeur est injecté ; N = 1 ⇒ résultat identique à aujourd'hui). Adapter leurs tests.
- [ ] **Step 5:** tests verts, commit `feat(shards): identifiants porteurs du shard`.

### Task 3: Configuration, instances et garde du nombre de shards

**Files:**
- Modify: `scheduler/SchedulerProperties.java` (classe `Moteur`), `src/main/resources/application.properties`, `execution/redis/MagasinRedis.java`
- Create: `execution/shard/InstancesRedis.java`
- Test: `ConfigurationParDefautTest` (existant), `src/test/java/com/homelab/app/execution/shard/InstancesRedisTest.java`

**Interfaces:**
- Produces: propriétés `scheduler.moteur.redis-hotes` (liste `hôte:port` séparée par des virgules ; vide = un seul Redis via `redis-hote`/`redis-port` actuels) et `scheduler.moteur.redis-coordinateur` (index dans la liste, défaut `0`) ; `Moteur.shards()`. `InstancesRedis(SchedulerProperties)` : `List<MagasinRedis> magasins()` (un par entrée), `MagasinRedis coordinateur()`. `MagasinRedis.verifierShards(int attendu)` : écrit `app0000:shards` si absent, **lève `IllegalStateException`** (« vider Redis ») si la valeur diffère.

- [ ] **Step 1: Tests** : `uneSeuleInstanceParDefaut`, `deuxHotesDonnentDeuxMagasins`, `coordinateurParDefautEstLeShardZero`, `indexDeCoordinateurHorsListeRefuse`, `demarrageRefuseSiLeNombreDeShardsDiffere` (Redis de test, base 15 : écrire `shards=2`, vérifier 3 lève), `hoteInjoignableRefuseSansRepliSurUnShard`.
- [ ] **Step 2:** échec. **Step 3:** implémenter ; mettre la ligne commentée + valeur par défaut dans `application.properties` (et la même valeur dans `SchedulerProperties`).
- [ ] **Step 4:** `ConfigurationParDefautTest` et les nouveaux tests verts. **Step 5:** commit.

### Task 4: Façade `MagasinShards` (routage, balayage de tous les shards, N = 1 inchangé)

**Files:**
- Create: `execution/shard/MagasinShards.java`, `execution/shard/ConfigurationShards.java`
- Modify: `execution/MagasinExecutions.java` (méthodes par défaut `int nombreDeShards() { return 1; }` et `MagasinExecutions pourShard(int shard) { return this; }`), câblage du bean `MagasinExecutions`
- Test: `src/test/java/com/homelab/app/execution/shard/MagasinShardsTest.java` (étend `ContratMagasinExecutions`), `ShardsRoutageTest.java`

**Interfaces:**
- Consumes: `ShardRouter`, `InstancesRedis`.
- Produces: `MagasinShards(ShardRouter, List<MagasinRedis> magasins, int coordinateur)` implémente **toute** `MagasinExecutions` :
  - par identifiant (`router.shardDe`) : `production`, `run`, `runs`, `runsPourEvaluation`, `transition`, `preparer`, `evaluee`, `reinscrire`, `cloturer`, `marquerEnErreur`, `enErreur`, `messageErreur`, `demarrerLot` (prises groupées par shard, résultats rendus dans l'ordre d'entrée), `remettreEnFile`, `referencerSiRunning`, `sortie`, `reouvrirProduction`, `lireProduction`, `epoch`, `estForce`, `agirSurRun`, `productionDuRun` et `localiserRun` (calcul, sans lecture), `attendreFille`/`attendants`/`retirerAttendant` (shard de la **fille**), archivage (`demanderArchivage`, `lireArchivable`, `purger`, `recharger`, `retirerRechargee`) ;
  - par chaîne : `creerProduction`, `derniereOccurrence`, `idProduction`, `chaineActive`, `productionsDeLaChaine`, `supprimerProductionsDeLaChaine`, `lireProductions(Set<Long>)` (groupé par shard) ;
  - balayage de tous les shards (équitable, tourniquet) : `prendre`, `aEvaluer`, `enFile`, `enFile(type)`, `relancerRetries`, `reprendrePrisesPerimees`, `retirerEcheancesDues`, `echeancesProgrammees`, `aArchiver`, `archivesEnAttente`, `enCoursTotal`, `productionsActives`, `evenements`/`finDuFlux` (curseur par shard, voir tâche 5) ;
  - sur tous les shards : `battreInstance` ; `instanceVivante` vrai si vivante sur l'un d'eux ; `instancesAvecRunsEnCours`, `runsEnCours`, `retirerDeLIndex` ;
  - quota K8S : `prendre(..., limiteGlobale, ...)` transmet à chaque shard `ceil(limiteGlobale / N)` (limite divisée par N, spec §5.3, choix du concepteur) ; test `quotaK8sDiviseParShard` ;
  - `nombreDeShards()` = N ; `pourShard(i)` = le `MagasinRedis` i.
  - Ressources et dépendantes : pour N > 1 lèvent `UnsupportedOperationException("ressources/liens : tâches 6 et 7")` ; au démarrage, `shards > 1` **refuse** de démarrer s'il existe des jobs de type AGENT (message explicite ; levé par la tâche 8).
  - Bean : `MagasinShards` si `shards > 1`, sinon le `MagasinRedis` unique, **sans façade** (N = 1 strictement inchangé).

- [ ] **Step 1: Tests** : `MagasinShardsTest` rejoue `ContratMagasinExecutions` avec N = 2 sur les bases 15 et 14 (les tests de ressources, de dépendantes et d'agents sont ignorés avec `assumeTrue` et un message renvoyant aux tâches 6, 7, 8) ; `ShardsRoutageTest` : une production créée pour une chaîne atterrit sur `shardDeChaine` et ses runs sur le même shard (vérifié sur la clé Redis) ; `localiserRunSansLecture` ; `filleSurUnAutreShardConclutLeParent` (parent et fille sur deux shards, fille purgée avant l'inscription, parent conclu `DONE_OK`) ; `demarrerLotRegroupeParShard` ; `uneSeuleInstanceNUtiliseAucuneFacade` (le bean est le `MagasinRedis`).
- [ ] **Step 2:** échec. **Step 3:** implémenter la façade et le câblage (`@ConditionalOnProperty` sur `scheduler.moteur.mode=redis`). **Step 4:** tests verts, puis la suite existante de `MagasinRedisTest` (N = 1) pour la non-régression. **Step 5:** commit `feat(shards): façade MagasinShards`.

### Task 5: Boucles par shard

**Files:**
- Modify: `execution/moteur/BoucleMoteur.java`, `execution/moteur/MoteurRedis.java`, `execution/moteur/EntretienMoteur.java`, `scheduler/run/FileDeFins.java`, `execution/archive/BoucleArchive.java`, `execution/archive/Archiveur.java`, `tempsreel/RelaisRedis.java`
- Test: `execution/moteur/BoucleMoteurShardsTest.java`, extensions de `MoteurRedisTest`, `ArchiveModeRedisTest` (déjà existants)

**Interfaces:**
- Consumes: `MagasinExecutions.nombreDeShards()`, `pourShard(int)`.
- Produces: pour chaque shard i, des fils `moteur-redis-<i>-prise-<k>` et `moteur-redis-<i>-evaluation` travaillant sur `magasin.pourShard(i)` (les fils de lancement et la logique du cycle restent communs) ; `FileDeFins` : une file par shard (`fins-par-lot-<i>-<j>`, groupement des fins par `shardDe(runId)`) ; un balayage d'orphelins et un verrou d'entretien **par shard** ; `Archiveur` et `RelaisRedis` : un consommateur et un curseur de flux par shard. N = 1 : noms de fils et comportement actuels inchangés.

- [ ] **Step 1: Tests** : `uneBoucleDePriseParShard` (N = 2 : deux familles de fils, chacune ne prend que dans son shard), `finsGroupeesParShard`, `archivageDesDeuxShards` (une production archivable sur chaque shard, `cycle()` les archive toutes), `relaisTempsReelLitLesDeuxFlux` (événement émis sur chaque shard publié une seule fois), `entretienParShardAvecSonVerrou`.
- [ ] **Step 2:** échec. **Step 3:** implémenter ; réglages existants (`prise-boucles`, `fins-threads`, `evaluation-threads`) **par shard**, documentés dans `application.properties`.
- [ ] **Step 4:** tests verts + `MoteurRedisTest`, `BoucleMoteur*`, `ArchiveModeRedisTest` (N = 1). **Step 5:** commit.

### Task 6: Coordinateur : compteurs de ressources en deux étapes

**Files:**
- Modify: `execution/redis/MagasinRedis.java`, `src/main/resources/redis/reserver-ressources.lua`, `liberer-ressources.lua`, `balayer-ressource.lua` ; **Create:** `reserver-jetons.lua`, `marquer-reserve.lua`, `liberer-jetons.lua`, `rendre-pris.lua` ; `execution/shard/MagasinShards.java`, `execution/moteur/MoteurRedis.java` (réveil)
- Test: `execution/shard/RessourcesShardsTest.java`, `MagasinRedisTest`/`RessourcesMagasinRedisTest` (existants, N = 1)

**Interfaces:**
- Produces (sur `MagasinRedis`, utilisées par la façade) : `ResultatReservation reserverJetons(long productionId, long runId, int tentative, List<BesoinRessource> besoins, Instant maintenant)` (coordinateur : tout ou rien, id croissant, idempotent par `(run, tentative)`, écrit `jetons:<run>`) ; `boolean marquerReserve(long productionId, long runId)` (shard du run : écrit `ressources`/`avecRessources` si le run est `WAITING` ou en attente) ; `int libererJetons(long runId)` (coordinateur, idempotent) ; `long versionLiberations()` (coordinateur : `ressourcesLiberees`). `reserverRessources` de la façade = `reserverJetons` puis `marquerReserve` ; en cas d'échec de `marquerReserve`, `libererJetons`.
- **Attente** : un run qui ne peut pas réserver reste `PENDING` avec `attenteRessource` **sur son shard** (`aReserver` local) ; chaque shard compare `versionLiberations()` à la dernière lue à chaque cycle et ré-essaie ses runs en attente. Plus de file d'attente sur le coordinateur. N = 1 : chemin actuel inchangé (un seul script).
- **Reprise TTL d'un run vivant non pris**, dans l'ordre de la spec §5.4 bis : (1) sur le shard, `rendre-pris.lua` (conditionnel : `PENDING`, réservation périmée, absent de `prises` ⇒ retire de `pret:<type>` et pose un marqueur « jetons à rendre ») ; (2) `libererJetons` sur le coordinateur ; (3) remise dans `aReserver`. Le balayage reprend à l'étape 2 si le marqueur existe.

- [ ] **Step 1: Tests** : `mutexNeSePrendQuUneFoisDepuisDeuxShards` (deux runs sur deux shards, mutex capacité 1 : un seul réserve), `reservationIdempotenteParTentative`, `runTueEntreReservationEtMarquageRendSesJetons` (interruption simulée après `reserverJetons`, balayage → jetons rendus), `runPendingPerimeNonPrisEstRepris` (et `runPrisDansLIntervalleNEstJamaisRepris`), `liberationReveilleLesDeuxShards`, `ordreDEquiteRespecteDansUnShard`.
- [ ] **Step 2:** échec. **Step 3:** scinder les scripts, implémenter les méthodes et la logique de la façade ; ressources de N > 1 ne lèvent plus d'exception. **Step 4:** tests verts (contrat de ressources à N = 2 réactivé, N = 1 intact). **Step 5:** commit.

### Task 7: Barrière des liens par relais sortant

**Files:**
- Modify: `src/main/resources/redis/cloturer.lua` (ajout de `aNotifier`), `execution/redis/MagasinRedis.java`, `execution/shard/MagasinShards.java`, `execution/moteur/BarriereLiens.java`, boucle d'évaluation de `MoteurRedis` ; **Create:** `execution/shard/RelaisBarriere.java`
- Test: `execution/shard/BarriereShardsTest.java`

**Interfaces:**
- Produces: `MagasinRedis.notificationsASortir(int n) : List<Long>` (productions dépendantes en attente de livraison, membres de `aNotifier`) et `acquitterNotification(long productionId)` ; la façade : `inscrireDependante(productionId, chaineSourceId, date)` écrit sur le shard de la **chaîne source** ; `RelaisBarriere.cycle()` par shard : pour chaque notification, `reinscrire(productionId, maintenant)` sur `shardDe(productionId)` (idempotent) puis `acquitterNotification`. Source et dépendante sur le même shard : chemin local actuel (sans relais).

- [ ] **Step 1: Tests** : `clotureNotifieUneDependanteSurUnAutreShard`, `notificationLivreeDeuxFoisSansEffetEnDouble`, `notificationNonPerdueSiLeRelaisSArreteAvantLAcquittement`, `memeShardNePasseParLeRelais`, barrière complète (production B attend A sur un autre shard, démarre après la clôture de A).
- [ ] **Step 2:** échec. **Step 3:** implémenter ; réactiver les tests de dépendantes à N = 2. **Step 4:** tests verts. **Step 5:** commit.

### Task 8: Agents par shard

**Files:**
- Modify: `execution/redis/MagasinRedis.java` (files d'agents), `execution/shard/MagasinShards.java`, `agent/RemiseDesRuns.java`
- Test: `execution/shard/AgentsShardsTest.java`, `MagasinRedisAgentsTest` (existant)

**Interfaces:** file prête `AGENT` par shard ; files et ensembles « en cours » par agent par shard ; `RemiseDesRuns` parcourt les shards (`pourShard(i)`) ; lève la garde « jobs AGENT » de la tâche 4.

- [ ] **Step 1: Tests** : `agentRecoitDesRunsDesDeuxShards`, `finDeRunAgentSurLeBonShard`, `agentHorsLigneNeFaitRienPerdre`. **Step 2:** échec. **Step 3:** implémenter, retirer la garde, réactiver les tests d'agents à N = 2. **Step 4:** verts. **Step 5:** commit.

### Task 9: Infrastructure N = 2, tableau de bord, mesure, documentation

**Files:**
- Modify: `k8s/` (StatefulSet `redis-moteur` à N réplicas + exporter par pod + scrape ; `deployment.yaml` : mode `redis` et réglages du moteur, `scheduler.moteur.redis-hotes`), `docs/RAPPORT-CHARGE-REDIS-2026-11-24.md` (résultats), `docs/RUNBOOK-APP0000.md` (procédure « changer N : vider Redis »), `CLAUDE.md` (paragraphe sur les shards)
- Tableau Grafana : CPU et commandes de Redis par `instance`.

- [ ] **Step 1:** déployer la branche sur le cluster avec N = 1 (non-régression : même jeu, ≥ 110 000 fins/min, p95 < 1 s). **Step 2:** passer à N = 2 (deux pods Redis, vider, redémarrer) ; mesurer par paliers comme le 2026-11-25 (débit, p95/p99, CPU de chaque Redis, de l'application et de PostgreSQL, répartition des productions par shard). **Step 3:** variante avec jobs prenant une ressource (≈ 10 % puis ≈ 50 % des runs) pour mesurer la charge du coordinateur. **Step 4:** consigner les chiffres, documenter, commit.
- Critère : N = 2 ≥ 1,7 × le plafond de N = 1 sans ressources ; sinon relever le facteur limitant (application, PostgreSQL, coordinateur) dans le rapport.
