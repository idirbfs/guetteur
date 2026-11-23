# Moteur Redis, lot 4 : files de prêts et démarrage acquitté par WAIT (#218), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les runs `WAITING` prêts passent `PENDING`, entrent dans les files de prêts, sont pris par n'importe quelle réplique (sans lease) dans la limite des places, démarrés `RUNNING` puis lancés **seulement si `WAIT` a été acquitté**.

**Architecture :**
- Nouveau composant `MoteurRedis` (paquet `execution.moteur`), qui n'existe qu'en `scheduler.moteur.mode=redis`. `RunScheduler`, `Engine` et `SchedulerTickRunner` ne changent pas. La création des productions reste au porteur du lease (lot 3) ; l'évaluation, la prise et le démarrage tournent sur toutes les répliques.
- Le magasin gagne : `preparer` (WAITING → PENDING + file), `aEvaluer` (productions à évaluer), `prendre` (script de prise), `demarrer` (PENDING → RUNNING, `WAIT`, remise si non acquitté), `remettreEnFile`.
- `SourceConfiguration` (port, implémentation postgres) donne au moteur la configuration : prérequis (DAG en cache par (chaîne, version)), priorité et ressources du job, contexte de métriques, et l'entité `Run` non persistée passée aux exécuteurs.
- Les exécuteurs existants sont réutilisés tels quels : le moteur appelle `RunStateService.annoncerPreDemarre` puis `dispatch`, donc `ExecutorSupport.start` ne refait pas le CAS postgres. En mode redis, `RunStateService` aiguille la garde `tentativeLancable`, la remise sans lancement et les fins vers `GardeRedis`, sans aucune écriture dans postgres (les fins sont le lot 5).

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 3).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.1, §5.3, §5.10, §5.11. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 4.

## Contraintes globales

- Mode par défaut `postgres`, en production et en test. En mode `postgres`, rien ne change (aucun bean du paquet `execution.moteur` n'existe, `RunStateService` garde son code : l'aiguillage ne s'active que si `GardeRedis` est présent).
- Topologie Redis répliquée (Sentinel), pas Cluster : un script peut toucher des clés globales (files de prêts, compteur K8S).
- Aucune clé Redis ne contient de secret ni de `taskPayload`.
- Toute nouvelle propriété : champ dans `SchedulerProperties.Moteur` et ligne commentée dans `application.properties`, même valeur par défaut.
- Un exécuteur n'écrit rien dans la table `run` en mode redis.
- Français dans le code, les commentaires et les messages.

## Décisions de conception (contrôleur et réalisateur)

1. **Périmètre.** Pas de fins ni d'avancement des successeurs (lot 5). Un run est « prêt » si tous ses prérequis (DAG relu depuis postgres, cache par (chaîne, version)) sont terminés dans le magasin et que leurs conditions sont satisfaites ; un saut opérateur compte comme `DONE_OK`. Un run dont une condition n'est pas satisfaite reste `WAITING` (son `SKIPPED` de propagation est le lot 5).
2. **Éligibilité d'une production anticipée.** La création inscrit la production dans `app0000:aEvaluer` avec pour score `prevueLe` (0 sinon). Seule une production dont le score est ≤ maintenant est évaluée : aucun run d'une production anticipée n'entre dans une file avant `prevueLe`.
3. **Priorité.** Lue dans postgres par `jobId` et mise en cache (pas de champ dans `EtatRun`, dont le constructeur est utilisé partout). Score de file = `(1000 - priorité) × 10¹² + (instant de mise en file en ms − 2026-01-01)` : plus la priorité est haute, puis plus le run est ancien, plus il sort tôt ; la valeur reste exacte en double (< 2⁵³).
4. **Ressources et agents.** Un run dont le job a des ressources, ou de type `AGENT`, passe `PENDING` avec un motif (« ressources : lot 8 », « agent : lot 13 ») mais n'est **pas** mis en file : il n'est jamais pris et ne bloque pas la tête de file. Les types sans exécuteur (portes, erreur d'application) ne sont pas mis en file non plus.
5. **Prise.** Script `prendre` : retire au plus `min(lot, places)` runs de `app0000:pret:<type>`, saute (et retire) les entrées périmées (run plus `PENDING`), pose `jeton = <instance>:<nonce>` (nonce = `INCR app0000:seq:jeton`), statut inchangé. Pour `K8S_JOB`, le plafond global est le compteur `app0000:k8s:enCours` (`INCRBY` par run pris, borne `scheduler.k8s.max-concurrent`). Sa décrémentation à la fin est le lot 5 ; la remise la décrémente.
6. **Démarrage.** `demarrer(production, run, jeton, maintenant)` : script PENDING → RUNNING (jeton identique, `tentative + 1`, `debut`, `instance` déduite du jeton, `retardMs` = maintenant − `pretLe`, jeton retiré), puis `WAIT wait-replicas wait-ms`. Moins de réplicas acquittés : script de remise (RUNNING → PENDING, `tentative - 1`, `debut` effacé, remis dans sa file) et résultat `NON_ACQUITTE` ; rien n'est lancé. `MagasinMemoire` : toujours acquitté, sauf `simulerNonAcquittement(true)` (tests).
7. **Garde de lancement et fins.** `GardeRedis.tentativeLancable` lit le hash du run (`HMGET statut instance tentative`) ; la correspondance run → production est mémorisée par le moteur au lancement. Les fins appelées par les exécuteurs journalisent un TODO explicite du lot 5 et incrémentent `scheduler_moteur_fins_non_traitees_total`, sans écrire dans postgres.
8. **Métriques SLA.** Au démarrage acquitté, `MetriquesSla.enregistrerDemarrage(...)` est appelé (environnement, chaîne, type, origine, position) ; `retardMs` n'est écrit que dans le magasin (liste blanche étendue).
9. **Boucle de consommation.** Un fil par réplique (`scheduler.moteur.prise-ms`, actif seulement si `scheduler.enabled`), sans lease ; `cycle()` est public pour les tests. Un cycle : évaluer les productions dues, puis pour chaque type ayant un exécuteur, prendre et démarrer.

## Points de vigilance pour la relecture

1. **Aucune double exécution.** Deux moteurs sur le même magasin : chaque run est pris par un seul (retrait de la file dans le script) et démarré une fois (jeton).
2. **Rien n'est lancé sans acquittement.** Un `NON_ACQUITTE` laisse le run `PENDING`, `tentative` inchangée, de nouveau dans sa file ; le compteur K8S est rendu.
3. **Aucune écriture postgres** pour un run du magasin : `RunStateService` aiguille avant tout accès au dépôt.
4. **Production anticipée** : jamais évaluée avant `prevueLe`.
5. **Scores** exacts (pas de perte de précision), priorité haute en premier.
6. **Aucun secret ni payload** dans une clé ; `SourceConfiguration` ne remet au magasin que des identifiants.

---

### Task 1: Magasin : mise en file des runs prêts et productions à évaluer

**Fichiers :**
- Modifier :
  - `execution/MagasinExecutions.java` ;
  - `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java` ;
  - `src/main/resources/redis/creer-production.lua` (inscrit `aEvaluer`) ;
  - `execution/redis/ScriptsLua.java` (retour liste).
- Créer : `src/main/resources/redis/preparer.lua`.
- Tests : `execution/ContratMagasinExecutions.java` (+ les deux sous-classes).

**Interfaces produites :**
- `boolean preparer(long productionId, long runId, double score, Instant maintenant)` : WAITING → PENDING, pose `pretLe` et `scorePret`, `ZADD app0000:pret:<type> score "<production>:<run>"`, événement ; faux si le run n'est plus `WAITING`.
- `List<Long> aEvaluer(Instant maintenant, int n)` : productions dont le score est ≤ maintenant, au plus n ; `void evaluee(long productionId)` : `ZREM`.
- `List<Long> enFile(JobType type)` (lecture, tests et diagnostic) : runs de la file, dans l'ordre de sortie.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `creationInscritLaProductionAEvaluer` ;
  - `productionAnticipeeNEstAEvaluerQuApresPrevueLe` ;
  - `evalueeRetireLaProduction` ;
  - `preparerPasseEnPendingEtMetEnFile` ;
  - `preparerUnRunDejaPendingNeFaitRien` ;
  - `fileTrieeParScore` : trois runs, scores 5, 1, 3 → ordre 1, 3, 5.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter les deux magasins et les scripts.
- [ ] **Étape 4 :** `MagasinMemoireTest` → SUCCÈS ; `MagasinRedisTest` sur le Redis d'essai → SUCCÈS ; `CreationRedisTest` inchangé → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): files de prêts et productions à évaluer dans le magasin (#218)`.

### Task 2: Magasin : prise des runs avec places et limite K8S

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`.
- Créer : `execution/Prise.java`, `src/main/resources/redis/prendre.lua`.
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :**
- `record Prise(long productionId, long runId, String jeton)`.
- `List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance)` : au plus `min(max, placesLibres)` ; `limiteGlobale` > 0 borne les runs en cours du type (compteur `app0000:k8s:enCours`, `K8S_JOB` seulement) ; `limiteGlobale` = 0 : aucune borne. Atomique, sans double prise.
- `int k8sEnCours()` (lecture).

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `priorisHauteSortEnPremier` : scores croissants → ordre de prise ;
  - `priseBorneeParLesPlaces` : 5 en file, `placesLibres=2` → 2 ; sans place → 0 et la file est intacte ;
  - `priseBorneeParLeLot` ;
  - `limiteGlobaleK8sRespectee` : 5 `K8S_JOB`, limite 2 → 2, puis 0 ; après remise d'un run, 1 de plus ;
  - `priseSautelEntreesPerimees` : un run passé `RUNNING` entre-temps est retiré sans être pris ;
  - `priseVideAvecJetonUnique` : deux jetons distincts ;
  - `deuxPrisesConcurrentesNePrennentJamaisLeMemeRun` : 2 fils, 200 runs → aucun doublon, 200 pris au total.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter. Le script lit `ZRANGE 0 n-1`, vérifie `statut == PENDING` sur chaque hash (clé reconstruite depuis `<production>:<run>`), retire (`ZREM`) toutes les entrées lues, pose `jeton`, incrémente le compteur K8S, renvoie les triplets.
- [ ] **Étape 4 :** tests mémoire puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): prise des runs prêts, places et limite K8S par script (#218)`.

### Task 3: Magasin : démarrage acquitté par WAIT et remise

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java` (liste blanche : `retardMs`), `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`.
- Créer : `execution/ResultatDemarrage.java`, `src/main/resources/redis/demarrer.lua`, `src/main/resources/redis/remettre.lua`.
- Tests : `execution/ContratMagasinExecutions.java`, `execution/MagasinRedisTest.java`.

**Interfaces produites :**
- `record ResultatDemarrage(Issue issue, long retardMs)`, `enum Issue { DEMARRE, NON_ACQUITTE, PERDU }` (`PERDU` : jeton ou statut différent).
- `ResultatDemarrage demarrer(long productionId, long runId, String jeton, Instant maintenant)`.
- `boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant)` : RUNNING → PENDING si le run est à cette instance (`tentative - 1`, `debut`, `instance` effacés, remis dans sa file avec son `scorePret`, compteur K8S rendu).
- `MagasinMemoire.simulerNonAcquittement(boolean)`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `demarrerPasseRunningEtIncrementeLaTentative` ;
  - `demarrerRefuseUnAutreJeton` : `PERDU`, run inchangé ;
  - `demarrerUneSecondeFoisEstPerdu` ;
  - `demarrerCalculeLeRetardDepuisLaMiseEnFile` ;
  - `remettreEnFileRendLaTentativeEtLaFile` ;
  - `remettreEnFileIgnoreUnRunPrisParUneAutreInstance` ;
  - dans `MagasinRedisTest` : `waitSansReplicaEstNonAcquitte` (`wait-replicas=1` sur le Redis d'essai : `NON_ACQUITTE`, run `PENDING`, `tentative` inchangée, de nouveau dans `pret:`) et `waitSansExigenceEstAcquitte` (`wait-replicas=0`).
  - dans `MagasinMemoireTest` : `nonAcquittementSimule` (mêmes assertions).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter. `MagasinRedis` lit `wait-replicas` et `wait-ms` dans `SchedulerProperties.Moteur` (le constructeur de test prend aussi ces deux valeurs) ; `WAIT` par `redis().dispatch(CommandType.WAIT, ...)` ou la commande Lettuce équivalente.
- [ ] **Étape 4 :** tests mémoire, puis Redis d'essai (`kubectl port-forward -n app0000 pod/redis-essai 16380:6379 &`, `-Dtest.redis.url=redis://127.0.0.1:16380/15`) → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): démarrage acquitté par WAIT et remise en file (#218)`.

### Task 4: Source de configuration et aiguillage de RunStateService

**Fichiers :**
- Créer (paquet `execution.moteur`) :
  - `SourceConfiguration.java` (port), `SourceConfigurationPostgres.java` ;
  - `GardeRedis.java`.
- Modifier : `scheduler/run/RunStateService.java` (aiguillage), `domain/Run.java` (`setId`), `scheduler/SchedulerProperties.java` et `application.properties` (`prise-ms`, `prise-lot`).
- Tests : `execution/moteur/SourceConfigurationTest.java`, `execution/moteur/GardeRedisTest.java`, `ConfigurationParDefautTest` (existant).

**Interfaces produites :**
- `SourceConfiguration` : `List<Prerequis> prerequis(long chaineId, int version, long etapeId)` (`record Prerequis(long etapeId, DependencyCondition condition)`, prérequis retirés exclus) ; `int priorite(long jobId)` ; `boolean aDesRessources(long jobId)` ; `Contexte contexte(long chaineId)` (`record Contexte(String environnement, String chaine)`) ; `Run construireRun(EtatProduction, EtatRun)` (entité non persistée : job, étape, production, chaîne, `attempt = tentative - 1`).
- `GardeRedis` : `Integer tentativeLancable(long runId)` ; `boolean remettreEnAttenteSansLancement(long runId)` ; `void memoriser(long runId, long productionId)` ; `void finNonTraitee(String operation, Long runId)`.
- `RunStateService` : champ `@Autowired(required = false) GardeRedis`. S'il est présent, `tentativeLancable`, `remettreEnAttenteSansLancement`, `markTerminal`, `markTerminalTentative`, `handleFailure`, `handleFailureTentative` et `terminerLot` lui sont déléguées **avant tout accès au dépôt**.
- Propriétés : `scheduler.moteur.prise-ms=100`, `scheduler.moteur.prise-lot=50`.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `SourceConfigurationTest#prerequisCachesParVersion` (une lecture tant que la version est la même, relue à une nouvelle version), `#prioriteEtRessourcesDuJob`, `#runConstruitSansEtrePersiste` (aucune ligne ajoutée à `run`, `attempt = tentative - 1`, job et chaîne lisibles) ;
  - `GardeRedisTest#tentativeLancableSeulementSiRunningACetteInstance`, `#runInconnuNEstPasLancable`, `#finNonTraiteeNEcritRienEnBase` (mode redis, magasin mémoire : `markTerminal` ne modifie aucune ligne de `run` et incrémente le compteur) ;
  - `ConfigurationParDefautTest` (échoue tant que les deux propriétés ne sont pas des deux côtés).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='SourceConfigurationTest,GardeRedisTest,ConfigurationParDefautTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** mêmes tests + `RunStateServiceTest` existants (mode postgres, inchangés) → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): source de configuration, garde de lancement et aiguillage des fins en mode redis (#218)`.

### Task 5: `MoteurRedis` : évaluation, prise, démarrage, lancement

**Fichiers :**
- Créer : `execution/moteur/MoteurRedis.java`, `execution/moteur/BoucleMoteur.java` (fil de la réplique).
- Modifier : `execution/moteur/GardeRedis.java` si besoin.
- Tests : `execution/moteur/MoteurRedisTest.java` (sans Spring : magasin mémoire, `SourceConfiguration` factice, exécuteur de test), `execution/moteur/MoteurRedisSimuleTest.java` (Spring, mode redis, magasin mémoire, vrais jobs SIMULE).

**Interfaces produites :**
- `MoteurRedis(MagasinExecutions, SourceConfiguration, Collection<RunExecutor>, GardeRedis, MetriquesSla, SchedulerMetrics, SchedulerProperties, ClockService, String instance)`.
- `void cycle()` : `evaluer()` puis, par type ayant un exécuteur (hors `AGENT`), prise + démarrage + lancement.
- `int evaluer()` : productions dues ; par run `WAITING` prêt : `preparer` (ou `PENDING` + motif pour ressources/agent) ; renvoie le nombre de runs préparés.
- Lancement d'un run pris : lecture, `demarrer` ; `DEMARRE` → mémoriser la production dans `GardeRedis`, `RunStateService.annoncerPreDemarre`, `dispatch`, `oublierPreDemarre` (dans `finally`), métriques (`runDispatched`, `enregistrerDemarrage`) ; `NON_ACQUITTE` ou `PERDU` → rien n'est lancé ; exception du `dispatch` → `remettreEnFile`.
- Métriques : `scheduler_moteur_prises_total{type}`, `scheduler_moteur_non_acquittes_total`.

- [ ] **Étape 1 : tests**, qui doivent échouer (sur le magasin mémoire) :
  - `runSansPrerequisPretALaCreation` : un run sans prérequis passe `PENDING` et entre dans sa file à l'évaluation ; un run avec prérequis non terminé reste `WAITING` ; un run dont le prérequis est un saut opérateur est prêt ;
  - `prioriteHauteSortEnPremier` : trois runs de priorités 0, 10, -5 → ordre de lancement 10, 0, -5 ;
  - `jamaisPlusQueLesPlaces` : 10 runs prêts, exécuteur à 3 places → 3 lancés, 7 restent `PENDING` dans la file, aucun `RUNNING` sans place ;
  - `limiteK8sGlobaleRespectee` : `scheduler.k8s.max-concurrent` = 2, 5 runs K8S_JOB → 2 lancés au plus, quel que soit le nombre de cycles ;
  - `sansAcquittementWaitRienNEstLance` : `simulerNonAcquittement(true)` → exécuteur jamais appelé, run `PENDING`, `tentative` inchangée, dans sa file ; acquittement rétabli → lancé au cycle suivant ;
  - `deuxInstancesNePrennentJamaisLeMemeRun` : deux moteurs sur le même magasin, 100 runs, cycles en parallèle → chaque run lancé exactement une fois ;
  - `productionAnticipeeNeDemarrePasAvantPrevueLe` : horloge avant `prevueLe` → rien ; après → lancé ;
  - `runAvecRessourcesNEstPasPris` (motif « ressources : lot 8 ») et `runAgentNEstPasPris` ;
  - `retardDeDemarrageEcritDansLeMagasinSeulement` ;
  - `MoteurRedisSimuleTest#unJobSimuleEstLanceSansEcrireEnBase` : vrai `SimuleExecutor`, aucune ligne dans `run`, run `RUNNING` dans le magasin.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='MoteurRedisTest,MoteurRedisSimuleTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter. `BoucleMoteur` : bean conditionné par `mode=redis` et `scheduler.enabled`, un fil daemon, arrêt propre ; une exception dans un cycle est journalisée et ne tue pas le fil.
- [ ] **Étape 4 :** tests du lot → SUCCÈS ; `CreationRedisTest` et les tests de mode postgres → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): moteur Redis, évaluation, prise et démarrage acquitté des runs (#218)`.

### Task 6: Vérifications finales

**Fichiers :** `CLAUDE.md` (paragraphe du moteur Redis), rapport.

- [ ] **Étape 1 :** Redis d'essai : `MagasinRedisTest` complet (prise, démarrage, `WAIT` non acquitté et acquitté, concurrence) puis arrêt du `port-forward`.
- [ ] **Étape 2 :** `mvn -q -o test` en entier ; rejouer seul tout échec connu pour instable.
- [ ] **Étape 3 :** commit `docs(moteur): lot 4 dans CLAUDE.md (#218)` si le fichier a changé.
