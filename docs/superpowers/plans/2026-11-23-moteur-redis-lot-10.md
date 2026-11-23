# Moteur Redis, lot 10 : lectures par `LecteurExecutions` (#224), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les écrans et métriques qui lisent des productions et des runs (page Runs, statistiques, compteurs d'exploitation, planning, durée prévue, parallélisme, SLA, listes de productions) lisent les productions **non archivées dans Redis** et les productions archivées dans postgres, et fusionnent. Les réponses JSON sont identiques à celles du mode `postgres`.

**Architecture :**
- Le magasin gagne UNE lecture en bloc (`lireProductions(chaines)`) : productions présentes dans `app0000:actives` avec leurs runs, sous forme de champs bruts (noms du §5.1 de la conception). Un script Lua en lit par paquet de 100 productions. Aucun nouveau script d'écriture, aucune clé d'index à tenir à jour par les scripts des autres lots.
- `LecteurExecutions` (paquet `execution.lecture`) transforme ces champs en vues (`ProductionVue`, `RunVue`) avec les noms (chaîne, environnement, job, agent) lus dans postgres et mis en cache, et construit les entités `Production`/`Run` non persistées pour le JSON des contrôleurs. Deux implémentations : `LecteurPostgres` (mode `postgres`, ne renvoie rien et `actif()` est faux : les écrans gardent leur SQL, comportement inchangé) et `LecteurRedis`.
- Règle de fusion (A4 : un run est actif OU archivé) : **Redis l'emporte**. Une production présente dans Redis masque la ligne postgres du même id (fenêtre entre l'`INSERT` de l'archiveur et la purge des clés). Les lectures de statut actif (en cours, parallélisme) ne lisent que Redis. Les cumuls `run_stat_*` restent alimentés par l'archive (lot 9).
- Chaque écran garde son SQL pour l'archive et ajoute la part Redis en Java, avec la même logique de filtre, de tri et de curseur.

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.7 (lectures exactes) et §5.1. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 10.

## Contraintes globales

- Mode `postgres` inchangé : `LecteurPostgres` est un bean sans effet ; aucun écran ne change de résultat.
- Aucun secret ni `taskPayload` lu ou rendu ; seul `details` (déjà exposé aujourd'hui) est repris.
- Pas d'écriture dans postgres par les lectures.
- Toute propriété nouvelle : `SchedulerProperties` + `application.properties` (aucune prévue).
- Les fichiers partagés ne reçoivent que des ajouts : `MagasinExecutions` (une méthode, deux records), `MagasinMemoire`/`MagasinRedis` (implémentation), `ScriptsLua` (une méthode), `Run`/`Production` (setters), repositories (méthodes nouvelles).
- Les champs que les lots suivants ajouteront au hash (`force`, `agent`, `finEnregistree`, `enErreur`, `parentRun`, `creeeLe`, `fin` de production…) sont lus s'ils existent et sinon valent leur défaut.

## Décisions

1. **Pas d'index `idx:*` dans ce lot.** Les maintenir exigerait de modifier les scripts d'écriture (`transition-run`, `preparer`, `demarrer`, `remettre`, et ceux du lot 5) en parallèle des autres lots. La lecture en bloc est exacte ; l'index par statut est un ajout ultérieur (voir le rapport). Les lectures n'utilisent que `chaines` comme restriction poussée dans le script.
2. **Fusion de la page Runs :** postgres est relu par curseur jusqu'à avoir `taille + 1` lignes non masquées (ou épuisement), puis fusionné avec les lignes Redis triées par la même clé.
3. **Compteurs, planning, durée prévue :** la part postgres est calculée par les requêtes existantes, la part Redis en Java ; les productions Redis déjà archivées sont retranchées de la part postgres (requêtes `…Hors`).
4. **Statistiques :** « en cours » vient de Redis seul (mode redis) ; séries et classements restent ceux des cumuls (alimentés par l'archive).

## Points de vigilance pour la relecture

1. Réponse JSON strictement identique entre les modes (mêmes champs, même ordre, mêmes nullités).
2. Aucune ligne comptée deux fois (production à la fois dans Redis et dans l'archive) ni perdue.
3. Droits : les filtres d'accès (`AppAuth.Acces`) s'appliquent aussi à la part Redis.
4. Page Runs : curseur, tri et `taille + 1` identiques ; une page ne manque aucune ligne à cause de la fusion.
5. Le mode `postgres` n'appelle jamais Redis.

---

### Task 1: Magasin : lecture en bloc des productions et de leurs runs

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java` (méthode + deux records), `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `execution/redis/ScriptsLua.java` (`executerBrut`).
- Créer : `src/main/resources/redis/lire-productions.lua`.
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :** `record RunLu(long id, Map<String,String> champs)`, `record ProductionLue(long id, Map<String,String> champs, List<RunLu> runs)`, `List<ProductionLue> lireProductions(Set<Long> chaines)` (vide = toutes ; triées par id).

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer : `lireProductionsRendChampsEtRuns`, `lireProductionsFiltreParChaine`, `lireProductionsVoitLesTransitions`, `lireProductionsNeRendPasUneProductionInconnue`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter (mémoire, Lua, Redis).
- [ ] **Étape 4 :** mémoire puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): lecture en bloc des productions du magasin (#224)`.

### Task 2: `LecteurExecutions`, vues et entités

**Fichiers :** créer `execution/lecture/{ProductionVue,RunVue,LecteurExecutions,LecteurPostgres,LecteurRedis,NomsDeConfiguration}.java` ; modifier `domain/Run.java` et `domain/Production.java` (setters des champs écrits par UPDATE ciblé).

**Interfaces produites :** `boolean actif()` ; `List<ProductionVue> productions(Set<Long> chaines)` ; `Production entite(ProductionVue)` ; `Run entite(RunVue)` ; `Set<Long> idsDuMagasin()`.

- [ ] **Étape 1 : tests**, qui doivent échouer : `LecteurRedisTest` (vue d'une production et d'un run, noms résolus, champs absents = défauts, entités de même JSON que celles de postgres), `LecteurPostgresTest` (rien, `actif()` faux).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=LecteurRedisTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** SUCCÈS. **Étape 5 :** commit `feat(moteur): LecteurExecutions, vues et entités non persistées (#224)`.

### Task 3: Page Runs : liste et « en cours » des statistiques

**Fichiers :** modifier `runs/ListeRuns.java`, `runs/StatistiquesRuns.java` ; créer `runs/FiltresRunsMemoire.java`. Tests : `ListeRunsRedisTest`, `StatistiquesRunsRedisTest` (jeu identique posé en postgres puis dans le magasin : JSON égal).

- [ ] **Étape 1 :** tests de parité (filtres statuts/types/environnements/chaînes/jobs/instances, texte, détails, code, tentatives, durée, retard, forcés, orphelins, droits, tris debut/fin/duree/retard, curseur sur plusieurs pages, masquage des lignes archivées et présentes dans Redis), qui échouent.
- [ ] **Étape 2 :** ÉCHEC. **Étape 3 :** implémenter. **Étape 4 :** SUCCÈS ; `RunsControllerTest` et tests existants de la page Runs inchangés (postgres).
- [ ] **Étape 5 :** commit `feat(moteur): page Runs lue dans le magasin et l'archive (#224)`.

### Task 4: Compteurs d'exploitation, planning et productions

**Fichiers :** modifier `scheduler/CompteursExploitationService.java`, `scheduler/PlanningService.java`, `web/MonitoringController.java`, `web/EnvironmentController.java`, `repository/ProductionRepository.java` et `RunRepository.java` (requêtes `…Hors`).

- [ ] **Étape 1 :** tests de parité : compteurs (production ouverte, `DONE_OK` avec run en échec, `SKIPPED`, date du jour, `plusAncienneDate`), planning (dernière occurrence par (chaîne, date)), `GET /productions` (tableau et page, filtres, tri), `/productions/summary`, `/productions/{id}/runs`, `dernierStatutParChaine`.
- [ ] **Étape 2 :** ÉCHEC. **Étape 3 :** implémenter. **Étape 4 :** SUCCÈS. **Étape 5 :** commit `feat(moteur): compteurs, planning et productions lus dans le magasin (#224)`.

### Task 5: Durée prévue, parallélisme, SLA

**Fichiers :** modifier `scheduler/ExpectedDurationService.java`, `scheduler/MetriquesParallelisme.java`, `scheduler/MetriquesSla.java`, `repository/RunRepository.java`.

- [ ] **Étape 1 :** tests : durée prévue (échantillons Redis + archive, dédoublonnés, forcés écartés, fenêtre de 10 par date de fin), parallélisme (toutes les combinaisons y compris à 0, WAITING/PENDING/RUNNING/HELD), SLA (`finsParEtape` fusionné).
- [ ] **Étape 2 :** ÉCHEC. **Étape 3 :** implémenter. **Étape 4 :** SUCCÈS. **Étape 5 :** commit `feat(moteur): durée prévue, parallélisme et SLA lus dans le magasin (#224)`.

### Task 6: Vérifications finales

- [ ] **Étape 1 :** Redis d'essai (`kubectl port-forward -n app0000 pod/redis-essai 16382:6379 &`, `-Dtest.redis.url=redis://127.0.0.1:16382/13`) : `MagasinRedisTest`, puis arrêt du `port-forward`.
- [ ] **Étape 2 :** `mvn -q -o test` en entier.
- [ ] **Étape 3 :** `CLAUDE.md` (paragraphe du moteur Redis), relecture indépendante (code-review, niveau high), corrections, nouveau test complet.
