# Moteur Redis, lot 6 : échéances, battement d'instance et réconciliation des orphelins (#220), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les temporisations sont des échéances datées que n'importe quelle réplique traite (retrait par `ZREM` conditionnel : une seule la prend), une réplique prouve sa vie par un battement, et les runs perdus (réplique morte, exécution jamais lancée) sont réconciliés comme en mode `postgres`.

**Architecture :**
- **Échéances.** Le zset `app0000:echeances` du lot 5 ne porte que les retries (`retry:<production>:<run>`, traités par le script `relancer.lua`, qui ignore les autres membres : un membre d'un autre type échu y resterait en tête de zset et affamerait les retries). Décision : les échéances de **suivi des runs** vivent dans un zset à part, `app0000:echeances:runs`, membre `timeout:<production>:<run>:<tentative>` (score = instant échu). Le script `echeances-dues.lua` retire (`ZREM`) les membres échus, au plus n, et rend ceux qu'il a retirés : la réplique qui les reçoit est la seule à les traiter. Un traitement qui échoue réinscrit l'échéance quelques secondes plus tard.
- **Battement.** `app0000:instance:<nom>` (chaîne avec TTL `scheduler.moteur.instance-ttl-s`, 10 s), réécrit toutes les `ttl / 3` par un fil dédié (`EntretienMoteur`), et au début de chaque cycle si aucun battement n'a eu lieu (une réplique n'a jamais un run `RUNNING` sans clé de vie).
- **Index des runs en cours par instance.** `app0000:enCours:<instance>` (ensemble de `<production>:<run>`), alimenté par `demarrer.lua`, vidé par `terminer.lua` et `remettre.lua`. Il peut garder un membre périmé (script futur qui quitte `RUNNING` sans le retirer) : le balayage vérifie l'état du run avant d'agir et retire le membre périmé.
- **Balayage des orphelins** (`EntretienMoteur.balayerOrphelins`, toutes les `scheduler.moteur.orphelins-ms`, 10 s, sous un verrou Redis court `app0000:verrou:orphelins` : une seule réplique à la fois). Pour chaque instance qui a des runs en cours et dont la clé de vie a expiré, chaque run `RUNNING` encore à cette instance :
  - types qui tiennent un thread de la JVM (exécuteurs ni sondés par poll ni à remise externe, plus `executionLocale` : SIMULE en mode thread) : échec code 500 « Réconcilié : l'instance X s'est arrêtée pendant l'exécution », **retries appliqués** (comme `echouerSiLanceePar`) ;
  - `AGENT`, `K8S_JOB`, `SUB_CHAIN`, et tout type non local : jamais touchés par cette règle (agent : attente sans fin ; K8S : poll ; sous-chaîne : poll).
- **Timeouts de runs** : à chaque lot démarré (acquitté), le moteur inscrit `timeout:<p>:<r>:<tentative>` à `début + max(scheduler.max-reconciliation-minutes, timeout du job / 60 + 5)` minutes (même seuil que `reconcileOrphans`), en un seul `ZADD` par lot. À l'échéance, si le run est encore `RUNNING` sur cette tentative et n'est ni `AGENT`, ni `K8S_JOB`, ni `SUB_CHAIN` : échec code 500 « exécution perdue, aucune fin après N min » (retries appliqués). Rattrape aussi une instance vivante dont l'exécution a disparu. Une tentative périmée est ignorée.
- **Run démarré jamais lancé** (retour de relecture du lot 5) : si `demarrerLot` ou la remise en file lève une exception après le CAS `RUNNING`, le run reste `RUNNING` sans exécution. Le moteur garde en mémoire la liste de ces prises et retente `remettreEnFile` à chaque cycle jusqu'à une réponse (vrai ou faux). Si la réplique meurt avant, le balayage de l'instance morte le traite.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 5).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.3 (temporisations), §5.8. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 6. Plan du lot précédent : `docs/superpowers/plans/2026-11-23-moteur-redis-lot-5.md`.

## Contraintes globales

- Mode `postgres` inchangé : tout est dans `execution.moteur` (bean conditionnel `mode=redis`) ou dans les magasins.
- Aucun secret ni `taskPayload` dans une clé : les membres d'échéance sont des identifiants et un numéro de tentative.
- Toute nouvelle propriété : champ dans `SchedulerProperties.Moteur` + ligne commentée dans `application.properties`, même valeur (`ConfigurationParDefautTest`).
- Fichiers partagés avec les autres lots touchés par de petits ajouts localisés : `MagasinExecutions` (fin de l'interface), `MagasinRedis` / `MagasinMemoire` (méthodes en fin de classe), `demarrer.lua` / `terminer.lua` / `remettre.lua` (une ligne chacun), `SchedulerProperties`, `application.properties`, `CLAUDE.md`.
- Un script futur qui fait quitter l'état `RUNNING` à un run (lot 12, opérateurs) doit retirer le run de `app0000:enCours:<instance>` ; l'oubli est toléré (membre périmé nettoyé par le balayage).
- Français dans le code, les commentaires et les messages.

## Points de vigilance pour la relecture

1. **Pas de fausse orpheline.** Un run d'une instance vivante n'est jamais échoué par la règle « instance morte ». Une instance qui n'a jamais battu ne peut pas avoir de run (le cycle bat d'abord).
2. **Une échéance n'est traitée que par une réplique** (`ZREM` atomique) ; un échec de traitement la réinscrit.
3. **Tentative périmée.** Un timeout ou une réconciliation sur une tentative qui n'est plus la courante ne conclut rien.
4. **Les retries ne sont pas affamés** par les échéances de suivi (zsets séparés).
5. **AGENT jamais réconcilié**, ni par l'instance morte, ni par le timeout.
6. **Le mode `postgres` est inchangé.**

---

### Task 1: Magasin : échéances de suivi des runs

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`.
- Créer : `src/main/resources/redis/echeances-dues.lua`.
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :**
- `void programmerEcheances(Map<String, Instant> echeances)` : un `ZADD` (inscrit ou déplace) par membre.
- `List<String> retirerEcheancesDues(Instant maintenant, int n)` : retire et rend au plus n membres échus (plus ancien d'abord), atomique.
- `List<String> echeancesProgrammees()` : tous les membres, dans l'ordre (lecture : tests, diagnostic).
- Constantes de format : `Echeance.timeout(production, run, tentative)` et `Echeance.lire(membre)` (record `Echeance(String type, long production, long run, int tentative)`), dans `execution/Echeance.java`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `echeancesDuesNeRendQueLesEchues` (avant : vide ; après : le membre, puis vide) ;
  - `echeanceRetireeUneSeuleFois` (16 fils : exactement un reçoit le membre) ;
  - `echeancesDuesRespecteLaBorneEtLOrdre` ;
  - `echeancesDeSuiviNeGenentPasLesRetries` (un `timeout:` échu en tête ne fait pas manquer un retry échu : `relancerRetries` remet le run) ;
  - `programmerEcheanceDeplaceLeMembre` ;
  - `echeanceFormatAllerRetour` (test unitaire de `Echeance`).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest -Dsurefire.forkCount=1` → ÉCHEC (compilation).
- [ ] **Étape 3 :** implémenter les deux magasins et le script.
- [ ] **Étape 4 :** `MagasinMemoireTest`, puis `MagasinRedisTest` sur le Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): échéances de suivi des runs dans le magasin (#220)`.

### Task 2: Magasin : battement d'instance, index des runs en cours et verrou court

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `src/main/resources/redis/demarrer.lua` (SADD), `terminer.lua` et `remettre.lua` (SREM).
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :**
- `void battreInstance(String instance, int ttlS, Instant maintenant)` et `boolean instanceVivante(String instance, Instant maintenant)` (Redis : clé avec TTL, `maintenant` ignoré).
- `record RefRun(long productionId, long runId)` ; `List<String> instancesAvecRunsEnCours()` ; `List<RefRun> runsEnCours(String instance)` ; `void retirerDeLIndex(String instance, RefRun ref)`.
- `boolean prendreVerrou(String nom, String detenteur, long ttlMs)` et `void rendreVerrou(String nom, String detenteur)` (ne rend que le verrou qu'on détient).

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `instanceVivanteApresBattementEtMorteApresLeTtl` ;
  - `runDemarreEstDansLIndexDeSonInstance` ; `runTermineRetryOuRemisSort` de l'index ;
  - `instancesAvecRunsEnCoursNeListeQueCellesQuiEnOnt` ;
  - `retirerDeLIndexRetireUnMembrePerime` ;
  - `verrouExclusifEtRenduSeulementParSonDetenteur` ; `verrouExpireApresSonTtl`.
- [ ] **Étape 2 :** `MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter (mémoire : index calculé depuis les runs `RUNNING`).
- [ ] **Étape 4 :** mémoire puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): battement d'instance, index des runs en cours et verrou court (#220)`.

### Task 3: Réglages et timeout du job dans la source de configuration

**Fichiers :**
- Modifier : `scheduler/SchedulerProperties.java` (`Moteur.orphelinsMs`), `application.properties`, `execution/moteur/SourceConfiguration.java` (`default Integer timeoutSecondes(long jobId)` rend `null`), `SourceConfigurationPostgres.java` (valeur du job, mis en cache avec la priorité).
- Tests : `ConfigurationParDefautTest`, `SourceConfigurationTest`.

- [ ] **Étape 1 : tests**, qui doivent échouer : valeur par défaut `orphelins-ms=10000` identique dans le fichier et le code ; `timeoutSecondes` d'un job avec et sans timeout, et d'un job inconnu (`null`).
- [ ] **Étape 2 :** implémenter ; `mvn -q -o test -Dtest='ConfigurationParDefautTest,SourceConfigurationTest' -Dsurefire.forkCount=1` → SUCCÈS.
- [ ] **Étape 3 :** commit `feat(moteur): réglage du balayage des orphelins et timeout du job (#220)`.

### Task 4: Entretien du moteur : battement, orphelins, timeouts, remises échouées

**Fichiers :**
- Créer : `execution/moteur/EntretienMoteur.java`.
- Modifier : `execution/moteur/MoteurRedis.java` (appel de l'entretien au début du cycle, inscription des timeouts par lot, liste des prises à remettre), `execution/moteur/GardeRedis.java` (rien si `echouer` convient).
- Tests : `execution/moteur/EntretienMoteurTest.java` (magasin mémoire, horloge fausse, exécuteurs factices).

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `retryRelanceAEcheance` : un échec avec retry est relancé quand l'horloge dépasse le délai, pas avant ;
  - `orphelinShellReconcilieApresMortDInstance` : run SHELL démarré par l'instance A, A ne bat plus, B balaie : run échoué (code 500) ou retry planifié, une seconde passe ne fait rien ;
  - `runDUneInstanceVivanteNEstPasReconcilie` ;
  - `runAgentJamaisReconcilie` (instance morte et timeout échu : le run AGENT reste `RUNNING`) ;
  - `runK8sEtSousChaineJamaisReconcilies` ;
  - `runPrisNonLanceRevientDansSaFile` : prise sans démarrage, après `prise-perimee-ms` un cycle d'une autre instance le remet dans sa file ;
  - `runDemarreJamaisLanceEstRemisEnFile` : `demarrerLot` ou la remise lève une exception : le cycle suivant remet le run `PENDING` en file ;
  - `timeoutEchoueLeRunPerdu` (instance vivante, échéance échue) ; `timeoutDUneTentativePerimeeIgnore` ;
  - `echeanceEnEchecEstReinscrite` ;
  - `balayageSousVerrouUneSeuleReplique` (deux entretiens, un seul balaie) ;
  - `lesRetriesNeSontPasAffames` (au moins un retry et des timeouts échus : le retry est relancé).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=EntretienMoteurTest -Dsurefire.forkCount=1` → ÉCHEC.
- [ ] **Étape 3 :** implémenter `EntretienMoteur` (battement par fil dédié et `assurerBattement()`, `balayerOrphelins`, `traiterEcheances`, compteurs `scheduler_moteur_orphelins_total{motif}`), puis le branchement dans `MoteurRedis` (collaborateur facultatif : les constructeurs existants restent valides).
- [ ] **Étape 4 :** tests ciblés, puis `MoteurRedis*Test` → SUCCÈS ; passe Redis réel (`MagasinRedisTest`).
- [ ] **Étape 5 :** commit `feat(moteur): battement, orphelins, timeouts et remises échouées en mode redis (#220)`.

### Task 5: Documentation

- [ ] Ajout court au paragraphe moteur Redis de `CLAUDE.md` ; mise à jour du tableau des lots de la feuille de route si besoin.
- [ ] Commit `docs(moteur): lot 6 dans CLAUDE.md (#220)`.

### Fin de lot

- [ ] `mvn test` complet (`-Dsurefire.forkCount=1` si la machine est chargée), relecture indépendante (skill code-review, niveau high), corrections, nouveau test complet.
