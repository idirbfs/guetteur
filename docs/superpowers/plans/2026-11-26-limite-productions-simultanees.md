# Limite de productions simultanées par application — Plan d'implémentation

> **Pour les agents :** compétence requise : superpowers:subagent-driven-development (recommandée) ou superpowers:executing-plans. Les étapes utilisent des cases à cocher (`- [ ]`).

**But :** borner les productions simultanées d'une application par une limite chiffrée pilotée à chaud (plafond global, dérogations par environnement et application, valeur choisie par l'application), précédée de deux filets de reprise dans le moteur Redis.

**Architecture :** deux filets dans `EntretienMoteur` (réévaluation de sécurité des productions actives, reprise des runs d'une instance morte) ; une table `limite_productions` + une colonne `chain.max_productions_simultanees` lues par un cache court (`LimitesProductions`) ; contrôle dans `TriggerScheduler` sous le verrou de chaîne existant ; API d'administration et champ calculé dans l'API des chaînes.

**Stack :** Java 25, Spring Boot 4.2, PostgreSQL + Flyway (H2 en test), Lettuce/Lua (tests Redis gardés par `-Dtest.redis.url`).

**Spec :** `docs/superpowers/specs/2026-11-26-limite-productions-simultanees-design.md` (ticket #256).

## Contraintes globales

- Tout en français (code, commentaires, messages, tests). Pas de `@Value` : propriétés typées dans `SchedulerProperties` + ligne commentée de même valeur dans `src/main/resources/application.properties` (`ConfigurationParDefautTest` échoue sinon).
- Schéma : une seule nouvelle migration `V49__limite_productions.sql`, SQL compatible H2 (`MODE=PostgreSQL`) et PostgreSQL ; jamais de modification des anciennes.
- Routes : double préfixe `/api/v1/...` et `/api/...` pour tout contrôleur ; droits `GLOBAL:ADMINISTRATION:READ|WRITE` (administration), `CHAINE:WRITE` (valeur d'une application).
- Ordre de verrous : ligne `chain` d'abord ; aucune écriture sur `chain.version` pour la limite ; audit sans autre donnée que l'ancienne et la nouvelle valeur.
- Les tests Redis passent par `-Dtest.redis.url=redis://localhost:16388/15` (Redis de test du cluster, `redis-essai-master`) ; la CI par défaut ne les exécute pas.

## Points de revue (cas que les tâches testent)

- Plafond abaissé sous la valeur choisie ou sous le nombre de productions déjà actives : les actives continuent, aucune nouvelle n'est créée, la valeur choisie est conservée.
- Deux répliques évaluant le même créneau : jamais plus de productions actives que la limite (verrou de chaîne).
- La réévaluation de sécurité ne retarde jamais un signal déjà plus proche et ne touche pas une production hors du shard courant.
- Un run `RUNNING` d'une instance **vivante** n'est jamais repris ; un run de l'instance courante non plus.
- Valeur 0, négative ou > 1 000 refusée (400) ; `ChainRequest` reste compatible avec les appels existants qui ne la fournissent pas.

---

### Tâche 1 : propriétés et port « productions actives »

**Fichiers :**
- Modifier : `src/main/java/com/homelab/app/scheduler/SchedulerProperties.java`, `src/main/resources/application.properties`
- Modifier : `src/main/java/com/homelab/app/execution/MagasinExecutions.java`, `execution/redis/MagasinRedis.java`, `execution/memoire/MagasinMemoire.java`, `execution/shard/MagasinShards.java`
- Test : `src/test/java/com/homelab/app/execution/ContratMagasinExecutions.java`

**Interfaces :**
- Produit : `scheduler.moteur.reevaluation-securite-s` (int, 300), `scheduler.moteur.reevaluation-lot` (int, 2000) ; `scheduler.limites.cache-ms` (long, 5000) dans une nouvelle classe imbriquée `Limites`.
- Produit : `record PageProductions(List<Long> ids, String curseur)` et `PageProductions MagasinExecutions.productionsActives(String curseur, int n)` (curseur `"0"` au début ; `curseur` renvoyé `"0"` = fin du parcours). `MagasinShards` la refuse (`UnsupportedOperationException`, « par shard »).

- [ ] **Étape 1 : test de contrat** `productionsActivesParcourtToutesLesProductionsParPages` : 7 productions actives créées, pages de 3, l'union des pages = les 7 identifiants, sans doublon, dernier curseur `"0"` ; les productions terminées n'y figurent pas.
- [ ] **Étape 2 : lancer le test, il doit échouer** (`mvn test -Dtest=MagasinMemoireTest`, méthode absente).
- [ ] **Étape 3 : implémenter** le port, `MagasinRedis` par `ZSCAN` sur `app0000:actives`, `MagasinMemoire` par parcours de ses productions actives ; ajouter les trois propriétés (champs, accesseurs, lignes commentées de mêmes valeurs).
- [ ] **Étape 4 : lancer** `mvn test -Dtest='MagasinMemoireTest,MagasinRedisTest,ConfigurationParDefautTest' -Dsurefire.forkCount=1 -Dtest.redis.url=redis://localhost:16388/15` → succès.
- [ ] **Étape 5 : commit** `feat(moteur): propriétés de reprise et parcours paginé des productions actives (#256)`.

### Tâche 2 : filet 1, réévaluation de sécurité

**Fichiers :**
- Modifier : `src/main/java/com/homelab/app/execution/moteur/EntretienMoteur.java`
- Test : `src/test/java/com/homelab/app/execution/moteur/EntretienReevaluationTest.java`

**Interfaces :**
- Consomme : `MagasinExecutions.productionsActives(String, int)`, `reinscrire(long, Instant)` (n'ajoute qu'en avançant le score : `ZADD LT`).
- Produit : `void EntretienMoteur.reevaluerActives(int shard, Instant maintenant)`, appelée depuis `entretenir(int shard)` au plus toutes les `reevaluation-securite-s` par shard ; mémorise le curseur par shard ; au plus `reevaluation-lot` productions par appel ; compteur `scheduler_moteur_orphelins_total{motif="reevaluation"}` (+ nombre de productions réinscrites).

- [ ] **Étape 1 : tests** (`MagasinMemoire`, horloge injectée) : (a) une production active absente de la file d'évaluation y est réinscrite au passage suivant l'échéance de `reevaluation-securite-s` ; (b) avant cette échéance, rien n'est réinscrit ; (c) une production déjà inscrite avec un score plus proche garde son score ; (d) 5 000 productions, lot de 2 000 : trois passages couvrent tout, dans l'ordre du curseur, sans reparcourir ce qui est fait.
- [ ] **Étape 2 : lancer, échec attendu.**
- [ ] **Étape 3 : implémenter** `reevaluerActives` et son appel dans `entretenir(shard)` (même garde d'erreurs que `balayerOrphelins`).
- [ ] **Étape 4 : lancer** `mvn test -Dtest='EntretienReevaluationTest,EntretienMoteurTest'` → succès.
- [ ] **Étape 5 : commit** `feat(moteur): réévaluation de sécurité des productions actives (#256)`.

### Tâche 3 : filet 2, reprise des runs d'une instance morte (index perdu)

**Fichiers :**
- Modifier : `src/main/java/com/homelab/app/execution/moteur/EntretienMoteur.java`
- Test : `src/test/java/com/homelab/app/execution/moteur/EntretienInstanceMorteTest.java`

**Interfaces :**
- Consomme : `MagasinExecutions.runs(long productionId)`, `instanceVivante(String, Instant)`, `reconcilier(MagasinExecutions, String, RefRun)` (existant), `programmerEcheances(Map)`, `Echeance.timeout(production, run, tentative)`.
- Produit : dans la passe de la tâche 2, pour chaque production de la page, tout run `RUNNING` dont `instance()` n'est ni l'instance courante ni vivante est repris : s'il tient un thread de la JVM morte, `reconcilier` (échec avec retries) ; sinon (type sondé hors `JAMAIS_RECONCILIES`) une échéance de timeout immédiate. Compteur `motif="instance_morte"` (existant).

- [ ] **Étape 1 : tests** : (a) run `RUNNING` d'une instance sans battement, absent de l'index `instancesAvecRunsEnCours`, de type exécuté dans la JVM : conclu en échec avec retry ; (b) run sondé du même cas : échéance de timeout programmée à l'instant ; (c) run `RUNNING` d'une instance vivante : intact ; (d) run de l'instance courante : intact ; (e) types `AGENT`, `K8S_JOB`, `SUB_CHAIN` : intacts.
- [ ] **Étape 2 : lancer, échec attendu.**
- [ ] **Étape 3 : implémenter** dans `reevaluerActives` (ou une méthode voisine appelée par elle) en réutilisant `reconcilier` et `tientUnThread`.
- [ ] **Étape 4 : lancer** `mvn test -Dtest='EntretienInstanceMorteTest,EntretienReevaluationTest,EntretienMoteurTest' -Dtest.redis.url=redis://localhost:16388/15` → succès.
- [ ] **Étape 5 : commit** `feat(moteur): reprise des runs d'une instance morte absents de l'index (#256)`.

### Tâche 4 : migration et service `LimitesProductions`

**Fichiers :**
- Créer : `src/main/resources/db/migration/V49__limite_productions.sql`, `src/main/java/com/homelab/app/scheduler/limites/LimiteProductions.java` (entité), `LimiteProductionsRepository.java`, `LimitesProductions.java`
- Modifier : `src/main/java/com/homelab/app/domain/Chain.java`
- Test : `src/test/java/com/homelab/app/scheduler/limites/LimitesProductionsTest.java`, `MigrationLimiteProductionsTest.java`

**Interfaces :**
- Produit : `Chain.getMaxProductionsSimultanees()/set…` (`Integer`, défaut 1) ; `LimitesProductions.plafond(Chain) : int` (application, sinon environnement, sinon global), `effective(Chain) : int` (min de la valeur choisie et du plafond), `rafraichir()` ; écritures `fixerGlobal(int)`, `fixerEnvironnement(long, int)`, `fixerApplication(long, int)`, `retirerEnvironnement(long)`, `retirerApplication(long)` avec rafraîchissement immédiat local.
- Table `limite_productions(id, portee, environment_id, chain_id, plafond, modifie_par, modifie_le)`, contrainte « une seule portée renseignée », unicité par portée, FK `ON DELETE CASCADE`, ligne `GLOBAL` à 1 ; `chain.max_productions_simultanees integer not null default 1`.

- [ ] **Étape 1 : tests** : résolution application > environnement > global ; limite effective = min ; plafond abaissé sous la valeur choisie (la valeur n'est pas réécrite) ; rafraîchissement : une écriture directe en base est vue après `cache-ms` (horloge injectée), l'écriture par le service tout de suite ; migration : ligne globale à 1, défaut 1 des chaînes existantes, cascade à la suppression d'une chaîne et d'un environnement (H2, et PostgreSQL embarqué comme `MigrationHierarchiePostgresTest`).
- [ ] **Étape 2 : lancer, échec attendu.**
- [ ] **Étape 3 : implémenter** la migration, l'entité, le dépôt et le service (cache en mémoire d'un instantané immuable, rafraîchi si plus vieux que `scheduler.limites.cache-ms`).
- [ ] **Étape 4 : lancer** `mvn test -Dtest='LimitesProductionsTest,MigrationLimiteProductionsTest,ConfigurationParDefautTest'` → succès.
- [ ] **Étape 5 : commit** `feat(limites): tables, colonne et service des limites de productions (#256)`.

### Tâche 5 : contrôle dans le déclencheur, retrait de l'option booléenne

**Fichiers :**
- Modifier : `scheduler/TriggerScheduler.java`, `scheduler/creation/RegistreProductions.java`, `RegistreProductionsPostgres.java`, `RegistreProductionsRedis.java`, `execution/MagasinExecutions.java` (+ `MagasinRedis`, `MagasinMemoire`, `MagasinShards`), `scheduler/SchedulerProperties.java`, `src/main/resources/application.properties`, `k8s/deployment.yaml`
- Supprimer : `src/test/java/com/homelab/app/CycliqueChevauchementTest.java`
- Test : `src/test/java/com/homelab/app/CycliqueLimiteTest.java`

**Interfaces :**
- Produit : `long RegistreProductions.nombreActives(long chaineId)` (remplace `chaineActive` dans le déclencheur ; Redis : cardinalité de `app0000:chaine:<id>:actives` + décompte PostgreSQL `PENDING`/`RUNNING` ; PostgreSQL : ce décompte) et `long MagasinExecutions.nombreProductionsActives(long chaineId)`.
- Contrôle : dans `createProductionIfAbsent`, créneau CYCLIC avec une production existante : si `nombreActives >= limites.effective(chain)` → comportement actuel (créneau à venir réévalué sans compte, créneau échu compté dans `scheduler_cycles_sautes_total`).
- Retire : `scheduler.creneaux.chevauchement-cyclique` (champ, accesseurs, ligne de `application.properties`, variable `SCHEDULER_CRENEAUX_CHEVAUCHEMENTCYCLIQUE` du Deployment).

- [ ] **Étape 1 : tests** `CycliqueLimiteTest` : limite 1 (défaut) = `CycliqueOccurrencesTest` inchangé ; limite 3 : trois productions simultanées, la quatrième ignorée et comptée ; créneau à venir non compté ; plafond global à 1 avec valeur choisie 3 : une seule ; plafond relevé à chaud (écriture du service) : la limite suivante s'applique au créneau d'après.
- [ ] **Étape 2 : lancer, échec attendu.**
- [ ] **Étape 3 : implémenter** le comptage, le contrôle, et retirer l'option booléenne partout.
- [ ] **Étape 4 : lancer** `mvn test -Dtest='CycliqueLimiteTest,CycliqueOccurrencesTest,AnticipationTest,ConfigurationParDefautTest,MagasinMemoireTest,MagasinRedisTest' -Dtest.redis.url=redis://localhost:16388/15` → succès.
- [ ] **Étape 5 : commit** `feat(creneaux): limite de productions simultanées dans le déclencheur (#256)`.

### Tâche 6 : API d'administration, champ de l'application, audit

**Fichiers :**
- Créer : `src/main/java/com/homelab/app/web/LimitesProductionsController.java`
- Modifier : `web/ChainController.java` (`ChainRequest`, lectures), `scheduler/AuditService` (usage)
- Test : `src/test/java/com/homelab/app/LimitesProductionsApiTest.java`

**Interfaces :**
- Routes (double préfixe) : `GET /admin/limites`, `PUT /admin/limites/global`, `PUT|DELETE /admin/limites/environnements/{code}`, `PUT|DELETE /admin/limites/applications/{id}` ; `PUT /chains/{id}` accepte `maxProductionsSimultanees` (constructeur à trois arguments de `ChainRequest` conservé) ; `GET /chains` et `GET /chains/{id}` ajoutent `limiteProductions {choisie, plafond, effective}`.
- Validation : entier de 1 à 1 000 (400 sinon) ; valeur d'application > plafond applicable : 400 avec le plafond dans le message.
- Audit : `UPDATE_LIMITE_PRODUCTIONS`, cibles `global`, `environment <id>`, `chain <id>`, détail ancienne et nouvelle valeur.

- [ ] **Étape 1 : tests** : droits (lecture/écriture administration, `CHAINE:WRITE`, 403 sinon) ; valeurs 0, -1, 1001 refusées ; valeur d'application au-dessus du plafond refusée, acceptée après relèvement du plafond ; DELETE d'une dérogation revient au plafond supérieur ; DELETE du global impossible ; `limiteProductions` présent dans les lectures ; l'audit contient ancienne et nouvelle valeur ; modifier la valeur ne bumpe pas `chain.version`.
- [ ] **Étape 2 : lancer, échec attendu.**
- [ ] **Étape 3 : implémenter** le contrôleur, l'extension de `ChainController` et les lectures calculées.
- [ ] **Étape 4 : lancer** `mvn test -Dtest='LimitesProductionsApiTest,ChainCrudAuditTest,ChainDefinitionApiTest'` → succès.
- [ ] **Étape 5 : commit** `feat(limites): API d'administration et champ limiteProductions (#256)`.

### Tâche 7 : documentation et vérification complète

**Fichiers :**
- Modifier : `CLAUDE.md` (section cycles : remplacer la règle « jamais de chevauchement » par la limite ; moteur Redis : les deux filets), `docs/RUNBOOK-APP0000.md` (réglage à chaud des limites, procédure de purge), `src/main/resources/application.properties`

- [ ] **Étape 1 : rédiger** les sections ci-dessus (français, mêmes valeurs que les propriétés).
- [ ] **Étape 2 : lancer** la suite complète `mvn test` puis la suite Redis (`-Dtest='*Shards*,MagasinRedisTest,Ressources*Test,MoteurRedis*Test,ArchiveModeRedisTest,Entretien*Test' -Dsurefire.forkCount=1 -Dtest.redis.url=redis://localhost:16388/15`) → succès (les tests instables connus passent isolément).
- [ ] **Étape 3 : commit** `docs(limites): CLAUDE.md et RUNBOOK (#256)`.

---

## Auto-revue

- **Couverture de la spec :** filets (tâches 2 et 3), modèle et données (4), contrôle (5), API, droits, audit, champ lisible (6), retrait de l'option booléenne (5), documentation (7). Hors périmètre respecté (pas de limite par job, pas d'interface, productions filles et manuelles inchangées).
- **Cohérence des noms :** `LimitesProductions.effective/plafond`, `nombreActives`, `productionsActives`, `reevaluerActives` sont utilisés à l'identique dans les tâches qui les consomment.
- **Proportion :** une tâche par livrable testable ; aucun corps de méthode n'est dicté.
