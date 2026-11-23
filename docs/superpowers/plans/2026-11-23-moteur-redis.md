# Moteur d'exécution sur Redis : plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development (recommandé) ou superpowers:executing-plans. Ce document est la **feuille de route par lots**. Chaque lot est livrable seul : une branche, une PR, un ticket. Il reçoit son plan détaillé tâche par tâche (`docs/superpowers/plans/2026-11-23-moteur-redis-lot-<n>.md`) au moment où il démarre. On écrit chaque plan détaillé contre le code réel du lot précédent, pas contre une projection.

**But :** l'état des productions et des runs actifs vit dans Redis, et toutes les répliques prennent le travail. PostgreSQL ne garde que la configuration, l'archive et les cumuls.

**Architecture :**
- Un port `MagasinExecutions`, avec une implémentation Redis (Lettuce + scripts Lua) et une implémentation mémoire (tests).
- Un drapeau `scheduler.moteur.mode=postgres|redis` permet de garder l'ancien moteur jusqu'à la bascule.
- `RunStateService` garde son API : son implémentation est choisie par le mode.

**Pile :** Java 21, Spring Boot 3.4, Lettuce (déjà présent), Redis 7.2 ou plus, PostgreSQL 16, H2 pour les tests.

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md`

## Contraintes globales

- Mode par défaut : `scheduler.moteur.mode=postgres`, en production comme en test, jusqu'au lot 15. Tous les tests existants restent en mode `postgres`.
- Aucune clé Redis ne contient de secret : valeur de variable secrète, mot de passe, `taskPayload` rendu.
- Topologie cible : Redis répliqué (1 maître + 2 réplicas sur 3 sites, Sentinel), **pas Redis Cluster** : un script peut toucher les clés d'une production et les clés globales (`app0000:actives`, `app0000:evenements`, `app0000:unique:*`). Ruling du 2026-11-23 (lot 1) : la compatibilité Cluster est abandonnée.
- Préfixe des clés : `app0000:`.
- Démarrage d'un run : script `PENDING → RUNNING`, puis `WAIT <wait-replicas> <wait-ms>` (défauts `1` et `500`), et seulement ensuite le lancement. Sans acquittement, aucun lancement.
- Toute nouvelle propriété a un champ dans `SchedulerProperties.Moteur` et une ligne commentée dans `application.properties`, avec la même valeur par défaut (`ConfigurationParDefautTest`).
- Contrat temps réel et routes REST inchangés.
- Toute PR : tests locaux (`mvn test`), ticket `Refs #<n>`, PR `Closes #<n>`.

## Points de vigilance pour la relecture

1. Une réplique meurt entre la prise d'un run et son lancement. Le run doit revenir dans sa file sans être lancé deux fois (lots 4 et 6).
2. `WAIT` n'est pas acquitté (Redis sans réplica). Rien ne doit être lancé, et le run doit redevenir `PENDING` (lot 4).
3. Une fin arrive pour une tentative périmée (retry déjà relancé). Elle doit être ignorée, comme `markTerminalTentative` aujourd'hui (lot 5).
4. Une reprise par un opérateur porte sur une production déjà archivée. Elle doit être rechargée dans Redis sans doublon dans l'archive (lots 9 et 12).
5. Redis coupe pendant une rafale de fins. Aucune fin ne doit être perdue, ni appliquée deux fois (lot 14).

---

## Lots

| Lot | Ticket | Contenu | Dépend de |
|---|---|---|---|
| 0 | homelab/platform-tools#5 | Redis 7.2 à version fixe dans le cluster (AOF, ressources), puis Sentinel 3 sites | — |
| 1 | #215 | Port `MagasinExecutions`, magasin mémoire, magasin Redis, suite de contrat, propriétés `scheduler.moteur.*` | 0 (Redis réel pour la suite sur demande) |
| 2 | #216 | Identifiants par blocs pris dans les séquences postgres | 1 |
| 3 | #217 | `TriggerScheduler` en mode redis : production et runs dans Redis, unicité | 1, 2 |
| 4 | #218 | Files de prêts (zsets), script de prise (places, limite K8S), `WAIT`, garde de lancement, `markRunningLot` redis | 3 |
| 5 | #219 | Script de fin : DAG en cache, conditions, portes, erreurs d'application, retries, clôture | 4 |
| 6 | #220 | Zset d'échéances (retries, timeouts, délai global, dépassements), vie des instances, orphelins | 5 |
| 7 | #221 | Barrière des liens entre applications, sous-chaînes | 5 |
| 8 | #222 | MUTEX et QUOTA dans Redis (réservation, compensation, TTL) | 4 |
| 9 | #223 | Archiveur (stream `archive`) : `INSERT` final par lots, `run_stat_*`, purge des clés | 5 |
| 10 | #224 | `LecteurExecutions` + index Redis : productions, runs, page Runs, compteurs, planning, durée prévue, métriques | 9 |
| 11 | #225 | Événements temps réel depuis le stream `evenements` | 5 |
| 12 | #226 | Forcer OK, sauter, abort, hold, reprise (avec réactivation de l'archive), relancer tout, audit | 9, 10 |
| 13 | #227 | Remise, `RECU`, `FINI`, `ARRETER`, supervision en mode redis | 4, 5 |
| 14 | #228 | Pause du moteur, fins gardées en mémoire et rejouées, métriques et alertes | 5 |
| 15 | #229 | Chargeur dans les deux sens, RUNBOOK, passage en production, charge de 200 000 jobs, mesure | tous |
| 16 | #230 | Suppression de l'ancien moteur (passes, réveil, filet, `LecteurDesRuns`, outbox…) | 15 validé |

Les lots 6, 7, 8, 11, 13 et 14 peuvent avancer en parallèle une fois le lot 5 livré.

---

## Lot 1 : magasin d'exécution (détail)

**Fichiers :**
- Créer :
  - `src/main/java/com/homelab/app/execution/MagasinExecutions.java` (port) ;
  - `execution/EtatProduction.java` et `execution/EtatRun.java` (records) ;
  - `execution/ResultatTransition.java` (enum `FAITE`, `PERDUE`, `ABSENTE`) ;
  - `execution/memoire/MagasinMemoire.java` ;
  - `execution/redis/MagasinRedis.java` et `execution/redis/ScriptsLua.java` ;
  - `src/main/resources/redis/creer-production.lua` et `src/main/resources/redis/transition-run.lua`.
- Modifier : `scheduler/SchedulerProperties.java` (classe imbriquée `Moteur`) et `src/main/resources/application.properties` (section `scheduler.moteur.*`).
- Tests :
  - `src/test/java/com/homelab/app/execution/ContratMagasinExecutions.java` (abstraite) ;
  - `MagasinMemoireTest` et `MagasinRedisTest`. Ce dernier est ignoré sans la propriété `test.redis.url`.

**Interfaces produites :**

```java
public interface MagasinExecutions {
    /** Crée la production et ses runs (WAITING) ; faux si (chaîne, date, occurrence) existe déjà. */
    boolean creerProduction(EtatProduction production, List<EtatRun> runs);
    Optional<EtatProduction> production(long productionId);
    Optional<EtatRun> run(long productionId, long runId);
    List<EtatRun> runs(long productionId);
    /** CAS atomique : statut attendu -> cible + champs ; publie un événement si FAITE. */
    ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible, Map<String, String> champs);
    /** Lit les événements publiés après l'identifiant donné ("0" = depuis le début), au plus n. */
    List<Evenement> evenements(String apres, int n);
}
public record EtatProduction(long id, long chaineId, LocalDate date, int occurrence, ProductionStatus statut, int versionChaine, Instant prevueLe) {}
public record EtatRun(long id, long productionId, long etapeId, long jobId, JobType type, RunStatus statut, int tentative,
                      Instant debut, Instant fin, String instance, Integer code, String motif) {}
public record Evenement(String id, long productionId, long runId, RunStatus statut) {}
```

**Propriétés** (valeurs par défaut) :

```
scheduler.moteur.mode=postgres
scheduler.moteur.redis-hote=
scheduler.moteur.redis-port=6379
scheduler.moteur.redis-sentinelles=
scheduler.moteur.redis-maitre=
scheduler.moteur.redis-base=1
scheduler.moteur.wait-replicas=1
scheduler.moteur.wait-ms=500
scheduler.moteur.instance-ttl-s=10
scheduler.moteur.archive-lot=500
```

Le mot de passe n'est pas une propriété : il vient de la variable d'environnement `SCHEDULER_MOTEUR_REDISMOTDEPASSE`, comme pour le relais temps réel.

- [ ] **Étape 1 : écrire la suite de contrat**, qui doit échouer :
  - `creerProductionPuisLire` : création, puis relecture de la production et de ses runs, tous `WAITING`, tentative 0 ;
  - `secondeCreationMemeCleRefusee` : faux, rien d'écrit ;
  - `transitionCasGagneUneSeuleFois` : 16 fils font `WAITING → PENDING` sur le même run, exactement 1 `FAITE` et 15 `PERDUE` ;
  - `transitionRunInconnuAbsente` ;
  - `transitionFaitePublieUnEvenement` : `evenements("0", 10)` contient (production, run, `PENDING`) ;
  - `aucunSecretNiPayloadDansLesChamps` : un champ `taskPayload` ou `secret` passé à `transition` lève `IllegalArgumentException`.
- [ ] **Étape 2 :** `mvn test -Dtest=MagasinMemoireTest` → ÉCHEC (classes absentes).
- [ ] **Étape 3 : `MagasinMemoire`**. Un `ReentrantLock` par production, pour avoir les mêmes garanties d'atomicité qu'un script.
- [ ] **Étape 4 :** `mvn test -Dtest=MagasinMemoireTest` → SUCCÈS.
- [ ] **Étape 5 : `MagasinRedis`**.
  - Scripts chargés par `SCRIPT LOAD` puis appelés par `EVALSHA` (rechargement sur `NOSCRIPT`).
  - Clés et champs du §5.1 de la conception.
  - Unicité par `SET NX` sur `app0000:unique:<chaine>:<date>:<occurrence>`.
  - Événements par `XADD app0000:evenements`.
- [ ] **Étape 6 :** `mvn test -Dtest=MagasinRedisTest -Dtest.redis.url=redis://127.0.0.1:6379/15` (port-forward vers le Redis du lot 0) → SUCCÈS. Sans la propriété, le test est ignoré.
- [ ] **Étape 7 : propriétés.** Ajouter `SchedulerProperties.Moteur` et les lignes de `application.properties`, puis lancer `mvn test -Dtest=ConfigurationParDefautTest` → SUCCÈS.
- [ ] **Étape 8 : bean conditionnel.** `@ConditionalOnProperty(name="scheduler.moteur.mode", havingValue="redis")` pour `MagasinRedis`. Lancer `mvn test` (suite complète) → SUCCÈS : le mode `postgres` est inchangé.
- [ ] **Étape 9 :** commit `feat(moteur): magasin d'exécution Redis et mémoire, contrat (#<ticket lot 1>)`.

## Lots 2 à 16 : livrables et tests qui les prouvent

Chaque lot reçoit son plan détaillé à son démarrage. On fixe ici le livrable et les tests d'acceptation.

- **Lot 2, identifiants.** `BlocsIdentifiants.prochainRun()` et `prochaineProduction()`. Une séquence postgres incrémentée de 10 000 par la migration `V48`, compatible H2. Tests :
  - `deuxReplicasNeSeChevauchentJamais` (2 instances, 50 000 ids, aucun doublon) ;
  - `idsCroissantsParBloc`.
- **Lot 3, création.** En mode redis, `TriggerScheduler.creerProduction` écrit dans le magasin et n'insère plus dans `production` ni dans `run`. `markFired` est inchangé. Tests :
  - `cycliqueSauteSiProductionActiveDansRedis` ;
  - `cronIdempotentMemeAvecProductionArchivee` ;
  - `productionsLieesCreeesEnCascade`.
- **Lot 4, démarrage.** Zsets `pret:<type>` (score = priorité × 10¹² + ancienneté), script `prendre(type, max, instance)` qui respecte les places et la limite K8S, `WAIT` avant le lancement. Tests :
  - `prioriteHauteSortEnPremier` ;
  - `jamaisPlusQueLesPlaces` ;
  - `sansAcquittementWaitRienNEstLance` ;
  - `deuxInstancesNePrennentJamaisLeMemeRun`.
- **Lot 5, fins.** Script `terminer(production, run, tentative, statut, code, details)` : CAS sur la tentative, conditions et portes à partir du DAG en cache (`CacheDag` par chaîne et version), retry planifié, clôture. Tests :
  - les scénarios existants de `EngineFlowTest`, `PorteMoteurTest`, `ErreurApplicationMoteurTest` et `SimuleExecutorTest`, rejoués en mode redis sur le magasin mémoire (classes de test paramétrées par mode) ;
  - `finDeTentativePerimeeIgnoree`.
- **Lot 6, échéances.** `app0000:echeances`, retrait par `ZREM` conditionnel, battement d'instance, réconciliation des orphelins. Tests :
  - `retryRelanceAEcheance` ;
  - `orphelinShellReconcilieApresMortDInstance` ;
  - `runAgentJamaisReconcilie` ;
  - `runPrisNonLanceRevientDansSaFile`.
- **Lot 7, liens et sous-chaînes.** Index `dependantes:<chaine>:<date>`, barrière, fille de sous-chaîne qui conclut le parent. Tests : les scénarios des tests existants sur les liens et les sous-chaînes, en mode redis.
- **Lot 8, ressources.** `ressource:<id>`, réservation tout ou rien en deux scripts avec compensation, `attenteRessource:<id>`. Tests :
  - `mutexUnSeulALaFois` ;
  - `quotaRespecte` ;
  - `compensationSiTransitionPerdue` ;
  - `ttlLibereUneReservationAbandonnee`.
- **Lot 9, archive.** `Archiveur` (groupe `archiveur`) : `INSERT ... ON CONFLICT DO NOTHING` par lots de `archive-lot`, `run_stat_*` alimentés depuis les mêmes données, suppression des clés après commit. Tests :
  - `productionArchiveeLisibleDansPostgres` ;
  - `archivageIdempotent` ;
  - `cumulsIdentiquesAuModePostgres`.
- **Lot 10, lectures.** `LecteurExecutions` + index `idx:*`, branché dans les contrôleurs, `runs/ListeRuns`, `StatistiquesRuns`, `CompteursExploitationService`, `PlanningService`, `ExpectedDurationService`, `MetriquesParallelisme`, `MetriquesSla`. Tests : les tests de ces écrans rejoués en mode redis, réponses JSON identiques.
- **Lot 11, temps réel.** Événements tirés du stream `evenements`, contexte inclus, et plus d'outbox en mode redis. Tests : `EmissionTempsReelTest` et `FanOutTempsReelTest` en mode redis.
- **Lot 12, opérateurs.** Scripts des actions, rechargement d'une production archivée, audit inchangé. Tests : `OperatorService` et les tests de reprise, de forcer OK et de saut, en mode redis, plus `repriseDUneProductionArchivee`.
- **Lot 13, agents.** `RemiseDesRuns`, `ResultatsAgent` et la supervision sur le magasin. Tests : les tests d'agents en mode redis.
- **Lot 14, panne Redis.** `EtatRedis` (connecté ou en pause), file de fins bornée et rejouée, métrique `scheduler_moteur_redis_disponible`, alerte. Tests :
  - `coupureRedisMetLeMoteurEnPause` ;
  - `finsRejoueesUneSeuleFoisApresReconnexion`.
- **Lot 15, bascule.** `ChargeurExecutions` dans les deux sens, RUNBOOK « Moteur Redis ». En production : Redis du lot 0, mode `redis`, puis charge de 200 000 jobs et mesure du SLA et du débit avec 2 répliques actives.
- **Lot 16, retrait.** Suppression de l'ancien moteur et du mode `postgres` après au moins 7 jours en production sans incident.
