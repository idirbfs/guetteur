# Moteur Redis, lot 7 : liens entre applications et sous-chaînes (#221), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, (1) la barrière des liens entre applications retient une production dépendante tant que les productions sources de la même date ne sont pas terminées, et la clôture d'une source la réévalue par l'index `app0000:dependantes:<chaine>:<date>` ; (2) une étape SUB_CHAIN crée (ou adopte, ou reprend) la production fille dans le magasin et **la clôture de la fille conclut le run parent**, sans poll ; (3) la référence de sortie d'un run (`subchain:<id>`) est lisible après sa fin.

**Architecture :**
- **Index des dépendantes.** Ensemble `app0000:dependantes:<chaineSource>:<date>` : les productions qui attendent une source pour cette date. L'évaluation d'une production dépendante s'y **inscrit AVANT** de lire l'état des sources (une clôture survenue entre la lecture et l'inscription ne serait sinon jamais vue). `cloturer.lua` réinscrit tous ses membres dans `aEvaluer` (score 0) puis supprime l'ensemble.
- **Barrière** (`BarriereLiens`, dans `execution/moteur`, créée par `MoteurRedis`) : mêmes règles que `RunScheduler.appliquerLaBarriereDesLiens` (prédécesseur de MÊME occurrence ou, à défaut, sa dernière occurrence de rang inférieur ; attente tant qu'un prédécesseur est `PENDING`/`RUNNING` ; sans production pour la date, attente tant que la date n'est pas passée, puis saut ; conditions `ON_SUCCESS`/`ON_FAILURE`/`ALWAYS`). Ne vaut que pour une production `PENDING` sans `parentRun` (une fille de sous-chaîne et une production déjà `RUNNING` y échappent). Production non satisfaite : runs `WAITING → SKIPPED` puis `cloturer(SKIPPED)` (qui réveille ses propres dépendantes, pour les liens `ALWAYS`).
- **Sources hors magasin** : une source archivée ou antérieure à la bascule se lit dans postgres (`SourceConfiguration.statutArchive`, requête `etatsDesSources` existante). Liens entrants : `SourceConfiguration.liensEntrants`.
- **Création en cascade** : déjà faite par `TriggerScheduler.creerProductionsDesSuccesseurs` via le registre (`RegistreProductionsRedis`), donc valable en mode redis sans changement ; elle est couverte par des tests.
- **Sous-chaîne.**
  - `EtatProduction` gagne `parentRunId`, `parentProductionId`, `parentEtapeId` (nuls hors fille ; champs `parentRun`, `parentProd`, `parentEtape` du hash). Le constructeur à 7 arguments est conservé.
  - Registre des attendants : `app0000:{p<fille>}:attendants` (ensemble de `<productionParent>:<runParent>:<tentative>`), qu'un run SUB_CHAIN (créateur ou adoptant) rejoint avec `attendreFille` ; si la fille est déjà close à l'inscription, le script la dit (conclusion immédiate) et l'ajoute à `app0000:aConclure`.
  - `cloturer.lua` ajoute la fille à `app0000:aConclure` quand elle a des attendants. `ConclusionSousChaines` conclut chaque attendant par `GardeRedis` (CAS sur la tentative : une tentative périmée est ignorée), le retire, puis vide `aConclure` ; elle est appelée juste après la clôture et **rejouée à chaque cycle** (filet : un arrêt entre la clôture et la conclusion ne perd rien).
  - `LanceurSousChaineRedis` reprend les règles de `SousChaineLanceur` (cible, cycles et profondeur à l'exécution, date + `offsetDays`, fille existante : `DONE_OK` adoptée, en cours adoptée, `DONE_KO`/`ABORTED` reprise seulement si créée par cette étape, sinon échec) sur le magasin. `SubChainExecutor` l'utilise quand il est présent (mode redis) ; sans lui, le comportement postgres est inchangé.
  - `reouvrirProduction` (script `reouvrir.lua`) : une fille `DONE_KO`/`ABORTED` créée par l'étape est rouverte pour une nouvelle tentative (runs `DONE_KO`/`ABORTED`/`SKIPPED` de propagation remis `WAITING`, `DONE_OK` et sauts opérateur conservés). Version minimale ; la reprise opérateur complète est le lot 12.
- **`outputRef`.** `sortie` d'un run (champ du hash, écrit par `referencerSiRunning`) n'est pas effacée par `terminer` ; `MagasinExecutions.sortie(production, run)` la rend, pour la sous-chaîne (`subchain:<id>`) et pour les lectures du lot 10.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 5).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.6. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 7. Plan du lot précédent : `docs/superpowers/plans/2026-11-23-moteur-redis-lot-5.md`.

## Contraintes globales

- Mode par défaut `postgres` : rien ne change (aucun bean nouveau hors mode redis ; `SubChainExecutor` n'aiguille que si `LanceurSousChaineRedis` est présent). Les tests existants restent verts.
- Aucun secret ni `taskPayload` dans une clé Redis : seuls des identifiants, des statuts et la référence `subchain:<id>`.
- Fichiers partagés (autres lots en parallèle) : ajouts localisés et minimaux dans `MagasinExecutions`, `MagasinRedis`, `MagasinMemoire`, `CLAUDE.md` ; nouvelles classes et scripts autant que possible. Aucune nouvelle propriété.
- Français dans le code, les commentaires et les messages.

## Décisions et limites assumées

1. **Variables de production hors lot.** La table `production_variable` référence `production(id)` : en mode redis aucune ligne `production` n'existe pour les productions actives, donc ni les `variables` (entrées de la fille) ni les `sorties` d'un payload SUB_CHAIN ne sont possibles. Elles sont **refusées explicitement** en mode redis (échec définitif avec un message clair). Les stocker est une décision de conception (clé Redis ou archive) à prendre avec le lot 9 / 10.
2. **Abort de la fille** (propagation depuis le parent) et **reprise opérateur** : lot 12 (`parentRun` et `parentProd` sont posés pour lui).
3. **Sonde (`poll`).** Aucun lot ne sonde encore les runs `RUNNING` en mode redis (lot 6). `SubChainExecutor.poll` est néanmoins branché sur le magasin : lien absent = lancement perdu relancé (idempotent), fille close = conclusion.
4. **Lecture des liens à chaque évaluation d'une production `PENDING` sans parent** : une requête indexée par évaluation ; la production passe `RUNNING` au premier démarrage, donc le nombre d'évaluations est borné. À mesurer au lot 15.

## Points de vigilance pour la relecture

1. **Aucune réévaluation perdue** : l'inscription dans l'index précède la lecture des sources ; la clôture réinscrit dans le même script que le changement de statut.
2. **Pas de saut à tort** : une source sans production pour la date n'est jamais sautée avant la fin de la date ; réveil programmé au début du jour suivant.
3. **Aucune conclusion de sous-chaîne perdue ni appliquée à une autre tentative** : attendant = (production, run, tentative), CAS sur la tentative, filet `aConclure`.
4. **Pas de fille orpheline évitable** : le lien et l'inscription suivent immédiatement la création ; un run arrêté entre-temps est signalé (journal) mais la fille n'est pas annulée (lot 12).
5. **Le mode `postgres` est inchangé** ; pas de secret dans une clé.

---

### Task 1: Magasin : index des dépendantes, clôture SKIPPED, sortie, parent d'une fille

**Fichiers :**
- Modifier : `execution/EtatProduction.java`, `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `src/main/resources/redis/cloturer.lua`.
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :**
- `EtatProduction(…, Long parentRunId, Long parentProductionId, Long parentEtapeId)` + constructeur à 7 arguments ; `avecStatut(ProductionStatus)`.
- `void inscrireDependante(long productionId, long chaineSourceId, LocalDate date)`, `void retirerDependante(...)`, `Set<Long> dependantes(long chaineSourceId, LocalDate date)` (lecture).
- `cloturer(…)` accepte `SKIPPED` ; réinscrit les dépendantes de (chaîne, date) dans `aEvaluer` et supprime l'ensemble.
- `Optional<String> sortie(long productionId, long runId)`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `inscrireDependanteEstIdempotenteEtLisible`, `retirerDependante` ;
  - `clotureReinscritLesDependantesDeLaMemeDate` (inscrites, absentes de `aEvaluer` après `evaluee`, présentes après la clôture ; autre date et autre chaîne non touchées ; ensemble vidé) ;
  - `clotureSkippedEstAcceptee` (production `SKIPPED`, retirée des actives, dans `aArchiver`) ;
  - `parentDUneFilleSeRelit` (création avec parent, relecture) et `parentAbsentHorsFille` ;
  - `sortieSurvitALaFinDuRun` (`referencerSiRunning` puis `terminer` : `sortie` toujours lisible) et `sortieVideSansReference`.
- [ ] **Étape 2 :** `mvn -q -o test -Dsurefire.forkCount=1 -Dtest=MagasinMemoireTest` → ÉCHEC (compilation).
- [ ] **Étape 3 :** implémenter les deux magasins, `cloturer.lua`.
- [ ] **Étape 4 :** `MagasinMemoireTest`, puis `MagasinRedisTest` sur le Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): index des dépendantes, clôture SKIPPED et sortie conservée dans le magasin (#221)`.

### Task 2: Magasin : attendants d'une fille, filet de conclusion, réouverture

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `MagasinMemoire.java`, `MagasinRedis.java`, `cloturer.lua`.
- Créer : `redis/attendre-fille.lua`, `redis/retirer-attendant.lua`, `redis/reouvrir.lua`, `execution/Attendant.java`.
- Tests : `ContratMagasinExecutions`.

**Interfaces produites :**
- `record Attendant(long productionId, long runId, int tentative)`.
- `boolean attendreFille(long filleId, Attendant a)` : inscrit ; renvoie vrai si la fille est DÉJÀ close (et l'ajoute alors à `aConclure`).
- `List<Attendant> attendants(long filleId)`, `void retirerAttendant(long filleId, Attendant a)` (vide `aConclure` quand il n'en reste aucun), `List<Long> fillesAConclure(int n)`.
- `boolean reouvrirProduction(long productionId, Instant maintenant)` : production `DONE_KO`/`ABORTED` → `RUNNING` ; runs `DONE_KO`/`ABORTED`/`SKIPPED` (hors saut opérateur) remis `WAITING` (tentative 0, fin/code/détails effacés) ; `enErreur` effacée ; réinscrite aux actives, aux actives de la chaîne et à `aEvaluer` ; faux sinon.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `attendreUneFilleEnCoursNeLaDitPasClose`, `attendreUneFilleCloseLaDitEtLAjouteAAConclure` ;
  - `clotureDUneFilleAvecAttendantsAjouteAAConclure` et `clotureSansAttendantNAjouteRien` ;
  - `retirerLeDernierAttendantVideAConclure` ;
  - `reouvrirRemetLesRunsEnEchecEtConserveLesDoneOkEtLesSautsOperateur`, `reouvrirRefuseUneProductionEnCours`, `reouvrirReinscritALEvaluerEtAuxActives`.
- [ ] **Étape 2 :** `MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** tests mémoire, puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): attendants d'une fille de sous-chaîne, filet de conclusion et réouverture (#221)`.

### Task 3: Configuration des liens et barrière dans MoteurRedis

**Fichiers :**
- Modifier : `execution/moteur/SourceConfiguration.java` (méthodes par défaut `liensEntrants`, `statutArchive`), `SourceConfigurationPostgres.java`, `execution/moteur/MoteurRedis.java`.
- Créer : `execution/moteur/BarriereLiens.java`.
- Tests : `SourceConfigurationTest`, `execution/moteur/BarriereLiensTest.java` (sans Spring, magasin mémoire, configuration factice).

**Interfaces produites :**
- `SourceConfiguration.LienEntrant(long departId, DependencyCondition condition)` ; `liensEntrants(long chaineId)` ; `statutArchive(long chaineId, LocalDate date, int occurrence)` (dernière occurrence de rang ≤ celui demandé).
- `BarriereLiens.evaluer(EtatProduction)` → `SATISFAITE | ATTENTE | NON_SATISFAITE` (inscription dans l'index d'abord ; réveil programmé au début du jour suivant si un prédécesseur n'a pas de production).
- `MoteurRedis.evaluerProduction` : barrière avant tout ; `NON_SATISFAITE` = `sauter` ; `ATTENTE` = rien (réveil par la clôture ou la date).

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `SourceConfigurationTest#liensEntrants`, `#statutArchiveDernierRangInferieur` ;
  - `BarriereLiensTest` : `barriereBAttendA`, `conditionSuccesSatisfaiteBDemarre`, `conditionSuccesNonSatisfaiteBSkipped`, `conditionEchecSatisfaiteBDemarre`, `conditionEchecNonSatisfaiteBSkipped`, `conditionToujoursBDemarreApresEchec`, `skippedNEstPasUnEchecPasDeCascade` (A sautée : B `ON_SUCCESS` sautée, `ALWAYS` démarre), `predecesseurSansProductionPourUneDatePasseeBSkipped`, `predecesseurSansProductionPourUneDateEnCoursBAttend` (et réveil programmé), `autreDateNeSatisfaitPas`, `memeOccurrenceDuPredecesseur` (cyclique : B occ. 1 attend A occ. 1, et retombe sur A occ. 0 si A n'a que celle-là), `plusieursPredecesseursOnAttendTous`, `filleDeSousChaineEtProductionRunningEchappentALaBarriere`, `finDeASansEvaluationPerdueEntreLectureEtInscription` (clôture de A pendant l'évaluation : B réinscrite), `sourceArchiveeLueDansPostgres` ;
  - bout en bout mémoire : `bDemarreQuandAEstCloturee` (cycles du moteur, runs lancés).
- [ ] **Étape 2 :** `mvn -q -o test -Dsurefire.forkCount=1 -Dtest='SourceConfigurationTest,BarriereLiensTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** les tests du lot, plus `MoteurRedisTest`, `MoteurRedisFinsTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): barrière des liens entre applications en mode redis (#221)`.

### Task 4: Sous-chaînes : lanceur, conclusion et exécuteur

**Fichiers :**
- Modifier : `scheduler/creation/RegistreProductions.java` et `RegistreProductionsRedis.java` (`creerFille`, parent lu dans `depuisEtat`), `scheduler/run/executors/SubChainExecutor.java`, `execution/moteur/MoteurRedis.java` (conclusion après clôture, rejeu à chaque cycle).
- Créer : `execution/moteur/ConclusionSousChaines.java`, `scheduler/LanceurSousChaineRedis.java`.
- Tests : `execution/moteur/ConclusionSousChainesTest.java` (sans Spring).

**Interfaces produites :**
- `RegistreProductions.creerFille(Chain, LocalDate, long parentProductionId, long parentRunId, long parentEtapeId, Instant)` (implémentation postgres : non supportée, jamais appelée).
- `ConclusionSousChaines.conclure(long filleId)` / `rejouer()` : lit le statut de la fille ; `DONE_OK` → `terminer(DONE_OK, 0)` ; `DONE_KO` → `echouer` (retries du job) ; `ABORTED` ou `SKIPPED` → `DONE_KO` sans nouvel essai ; pour chaque attendant dont le run est `RUNNING` sur la tentative inscrite.
- `LanceurSousChaineRedis.lancer(Run)` / `sonder(Run)`.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `ConclusionSousChainesTest` : `filleDoneOkConclutLeParentDoneOk`, `filleDoneKoFaitEchouerLeParent` (retry si le job en a), `filleAbortedConclutDoneKoSansEssai`, `tentativePerimeeEstIgnoreeEtRetiree`, `conclusionRejoueeUneSeuleFois`, `plusieursAttendantsSontTousConclus` (étapes partageant la fille), `rejouerReprendUneConclusionInterrompue` (fille close, attendants restants dans `aConclure`).
- [ ] **Étape 2 :** `mvn -q -o test -Dsurefire.forkCount=1 -Dtest=ConclusionSousChainesTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter (le lanceur est validé par les tests Spring de la tâche 5).
- [ ] **Étape 4 :** tests de la tâche → SUCCÈS ; `MoteurRedisTest`, `SubChainEngineTest` (postgres) inchangés.
- [ ] **Étape 5 :** commit `feat(moteur): sous-chaînes en mode redis, la clôture de la fille conclut le parent (#221)`.

### Task 5: Scénarios existants rejoués en mode redis

**Fichiers :**
- Créer : `src/test/java/com/homelab/app/execution/moteur/LiensRedisTest.java`, `SousChaineRedisTest.java` (Spring, `scheduler.moteur.mode=redis` et `scheduler.moteur.magasin=memoire`, exécuteur SHELL réel `true`/`false`), outillage `RedisTestBase` (applications, chaînes, étapes, productions créées par le registre, boucle `moteur.cycle()`).

- [ ] **Étape 1 : liens** (`LiensApplicationsMoteurTest`) : `creationAutomatiqueSansDeclencheurPropreMemeDateIdempotente`, `creationEnCascade`, `bAvecDeclencheurPropreNEstPasCreeeAutomatiquement`, `declencheurInactifOuManuelNeCompteraPas`, `barriereBAttendA`, les cinq conditions, `skippedNEstPasUnEchec`, `predecesseurSansProduction…` (date passée / en cours), `autreDateNeSatisfaitPas`.
- [ ] **Étape 2 : sous-chaînes** (`SubChainEngineTest`) : `laFilleReussitEtLEtapeAussi` (lien `subchain:<id>` lisible après la fin, `parentRun`), `laFilleEnEchecFaitEchouerLEtapeEtSauteLAval`, `dateDeLaFilleEstCelleDuParentPlusLeDecalage`, `sousChainesImbriqueesSurTroisNiveaux`, `ciblesParNomDansLApplicationDuJobEtDansUneAutreApplication`, `plusieursSousChainesSeDeroulentEnParallele`, `deuxEtapesVisantLaMemeFilleLaPartagent`, `filleDejaTermineeOkEstAdopteeSansRienRejouer`, `filleDejaEnCoursEstAdopteeEtAttendue`, `filleEnEchecCreeeParUneAutreOrigineFaitEchouerLEtape`, `chaineCibleSansEtapeActiveEstRefusee`, `payloadOuCibleInvalideEchoueSansNouvelleTentative`, `cycleForgeEstRefuse`, `chaineQuiSeCibleElleMemeEstRefusee`, `profondeurMaximale`, `uneNouvelleTentativeDeLEtapeReprendLaFille`, `variablesEtSortiesRefuseesEnModeRedis` ; `lesRunsSubChainNeSontJamaisReconcilesCommeOrphelins` n'a pas d'objet (pas de réconciliation au lot 5).
- [ ] **Étape 3 :** rouge d'abord (une classe de test sans l'implémentation de la tâche 4 ne compile pas ou échoue), puis vert. Aucune ligne dans les tables `production` et `run`.
- [ ] **Étape 4 :** commit `test(moteur): scénarios des liens et des sous-chaînes rejoués en mode redis (#221)`.

### Task 6: Vérifications finales

**Fichiers :** `CLAUDE.md` (paragraphe du moteur Redis, ajout court), rapport.

- [ ] **Étape 1 :** Redis d'essai (`kubectl port-forward -n app0000 pod/redis-essai 16385:6379`, base 10) : `MagasinRedisTest` complet ; arrêt du `port-forward`.
- [ ] **Étape 2 :** `mvn -q -o test` en entier ; rejouer seul tout échec connu pour instable.
- [ ] **Étape 3 :** relecture indépendante (`code-review`, niveau high), corrections, nouveau `mvn test`.
- [ ] **Étape 4 :** commit `docs(moteur): lot 7 dans CLAUDE.md (#221)`.

## Reste explicitement hors du lot

Variables de production en mode redis (entrées et sorties de sous-chaîne), abort et reprise opérateur complète des filles (lot 12), sonde des runs `RUNNING` et orphelins (lot 6), archive et lecture des productions archivées (lots 9, 10).
