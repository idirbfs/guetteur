# Moteur Redis, lot 5 : fins, retries, propagation et clôture (#219), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les fins de runs (succès, échec, retry) sont écrites dans le magasin par script avec un CAS sur la tentative ; l'avancement des successeurs (conditions, portes, erreur d'application, saut de propagation) et la clôture des productions sont déclenchés par l'événement de fin. Le moteur n'écrit toujours rien dans la table `run`.

**Architecture :**
- `terminer.lua` : un seul script pour une fin (CAS `RUNNING` + tentative → `DONE_OK`/`DONE_KO`) ou un retry planifié (`RUNNING` + tentative → `PENDING` avec `prochainEssai`, entrée `retry:<production>:<run>` dans `app0000:echeances`). Il rend la place K8S, retire le run de la correspondance run → production et **réinscrit la production dans `app0000:aEvaluer`** (événementiel : plus de famine d'évaluation).
- `MoteurRedis.evaluer()` change de modèle : la production est retirée de `aEvaluer` AVANT lecture (une fin survenue ensuite la réinscrit), puis évaluée jusqu'à stabilité : runs prêts → `PENDING` + file ; runs dont une condition n'est pas satisfaite → `SKIPPED` (propagation) ; portes (`PorteLogique`) et jobs `ERREUR_APPLICATION` évalués sans exécuteur ; clôture si tous les runs sont terminaux.
- Le DAG reste celui du lot 4 (`SourceConfiguration.prerequis`, cache par (chaîne, version)), complété par la configuration de fin (retries, propagation d'erreur, payload d'une porte, message d'erreur rendu).
- `GardeRedis` traite les fins que `RunStateService` lui délègue (`markTerminal`, `markTerminalTentative`, `handleFailure`, `handleFailureTentative`, `terminerLot`, `referencerSiRunning`).
- Retours du lot 4 traités : compteur K8S rendu à la fin, reprise des prises périmées, réinscription événementielle, `WAIT` sur des connexions dédiées et par lot, correspondance run → production dans Redis.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 4).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.3, §5.4, §5.8. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 5. Plan du lot précédent : `docs/superpowers/plans/2026-11-23-moteur-redis-lot-4.md`.

## Contraintes globales

- Mode par défaut `postgres` : rien ne change (aucun bean du paquet `execution.moteur`, `RunStateService` n'aiguille que si `GardeRedis` est présent). Ses tests restent verts.
- Aucun secret ni `taskPayload` dans une clé Redis : `details` est écrit masqué par l'exécuteur et borné à `EtatRun.DETAILS_MAX` ; le message d'une erreur d'application est rendu puis masqué avant d'atteindre le magasin.
- Toute nouvelle propriété : champ dans `SchedulerProperties.Moteur` et ligne commentée dans `application.properties`, même valeur (`ConfigurationParDefautTest`).
- Un exécuteur n'écrit rien dans la table `run` en mode redis.
- Topologie répliquée sans Cluster : un script peut toucher des clés globales.
- Français dans le code, les commentaires et les messages.

## Décisions de conception (contrôleur et réalisateur)

1. **Fin atomique, avancement par événement.** Le script de fin ne parcourt pas le DAG (la conception de la feuille de route le prévoyait ; le lot 4 a retenu une évaluation en Java sur le DAG en cache, déjà testée). La fin réinscrit la production dans `aEvaluer`, et l'évaluation applique conditions, portes, propagation et clôture. Écart assumé : une lecture de la production par fin, mais plus de passe sur toutes les productions. Le script de fin tout-en-un pourra venir avec la mesure du lot 15.
2. **CAS sur la tentative.** La tentative du magasin est celle d'après le démarrage (1 pour le premier lancement) : c'est ce que `tentativeLancable` rend aux exécuteurs. `terminer` avec une tentative n'agit que si le run est `RUNNING` sur cette tentative ; sans tentative (poll, lot), le run `RUNNING` est conclu. Une fin d'un run `ABORTED` ou déjà terminé est `PERDUE`.
3. **Retry.** Décidé par `GardeRedis` (comme `RunStateService.delaiDeRelanceMs`) : il y a un nouvel essai si `tentative < 1 + retryCount` ; délai `retryDelaySeconds` (60 par défaut). Le retry rend le run `PENDING` avec `prochainEssai` et l'entrée `retry:<p>:<r>` dans `app0000:echeances` (score = instant) ; `relancerRetries` retire l'entrée par `ZREM` (une seule réplique la prend) et remet le run dans sa file à son rang d'origine. Le zset d'échéances est généralisé au lot 6.
4. **Évaluation.**
   - `evaluee(id)` d'abord, lecture ensuite : une fin concurrente réinscrit la production, aucune évaluation n'est perdue ; une production qui attend seulement des runs en cours n'a plus besoin de rester inscrite.
   - Les runs sont préparés même sans exécuteur local (un autre réplique le prend) ; la décision « pas d'exécuteur nulle part » n'a plus de sens ici.
   - Une porte vraie finit `DONE_OK`, fausse `SKIPPED` (non saut opérateur), payload ou arité invalides `DONE_KO`. Une erreur d'application dont les prérequis sont satisfaits marque la production en erreur (premier message conservé) puis finit `DONE_OK`.
   - Prérequis terminés mais condition non satisfaite : `SKIPPED` de propagation (compte comme échec pour l'aval, sauf saut opérateur).
5. **Clôture.** `cloturer` (script) ne passe la production à `DONE_OK`/`DONE_KO` que si aucun run n'est `WAITING`/`PENDING`/`RUNNING`/`HELD` au moment du script ; elle la retire de `actives`, des actives de la chaîne et de `aEvaluer`, et l'ajoute au flux `app0000:archive` (consommé au lot 9). `DONE_KO` si un run est `ABORTED`, ou `DONE_KO` dont le job propage son erreur (`propagerErreur`), ou si la production est en erreur. `RUNNING` est posé par `demarrer` au premier démarrage.
6. **Prises périmées.** `prendre` inscrit chaque prise dans `app0000:prises` (score = instant de prise). `reprendrePrisesPerimees(maintenant, delai, n)` remet dans leur file les runs `PENDING` qui portent encore un jeton depuis plus de `scheduler.moteur.prise-perimee-ms` (30 000) : réplique morte entre prise et démarrage, ou lancement abandonné. Le compteur K8S est rendu. Le démarrage, la remise et la fin retirent la prise.
7. **WAIT.** `WAIT` ne couvre que les écritures de SA connexion : le script de démarrage et le `WAIT` partent donc de la même connexion, empruntée à un petit ensemble de connexions dédiées (`scheduler.moteur.wait-connexions`, 4), pour ne plus bloquer la connexion partagée pendant l'attente. Le démarrage se fait par lot de prises : un seul `WAIT` acquitte tout le lot, qui est remis en file si le nombre de réplicas n'est pas atteint.
8. **Correspondance run → production.** Hash `app0000:runProd` (run → production), posé par `demarrer`, retiré par la fin, la remise et le retry : il ne contient que les runs `RUNNING`. `GardeRedis` n'a plus de table en mémoire.
9. **Compteur K8S.** Rendu par `terminer` (fin ou retry) et par la remise ; jamais négatif.
10. **Alertes et SLA de fin.** `AlertService` et `MetriquesSla.terminePlusTard` lisent la table `run` : hors périmètre (lectures du lot 10, panne du lot 14). Les métriques `scheduler_runs_termines_total` et `scheduler_productions_ko_total` sont émises.

## Points de vigilance pour la relecture

1. **Aucune fin perdue ni appliquée deux fois.** Une fin rejouée (même tentative) est `PERDUE` à la seconde application ; une fin d'une tentative périmée ne conclut jamais la suivante.
2. **Aucune évaluation perdue.** `evaluee` AVANT lecture ; la fin réinscrit dans le même script que le CAS.
3. **Clôture exacte.** Jamais de production terminée avec un run actif (relecture dans le script) ; jamais de clôture double (CAS sur le statut de la production).
4. **K8S.** Le compteur revient à zéro quand tous les runs K8S ont fini, quelle que soit la voie (succès, échec, retry, remise, prise périmée).
5. **WAIT.** Le script de démarrage et le `WAIT` d'un lot partent de la même connexion ; une connexion fermée n'est jamais rendue à l'ensemble.
6. **Pas de secret ni de payload** dans une clé ; le mode `postgres` est inchangé.

---

### Task 1: Magasin : fins, retries et correspondance run → production

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java` (méthodes, liste blanche : `details`, `sortie`), `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `src/main/resources/redis/demarrer.lua` (pose `runProd`), `src/main/resources/redis/remettre.lua` (retire `runProd`).
- Créer : `src/main/resources/redis/terminer.lua`, `src/main/resources/redis/relancer.lua`.
- Tests : `execution/ContratMagasinExecutions.java`.

**Interfaces produites :**
- `ResultatTransition terminer(long productionId, long runId, Integer tentative, RunStatus cible, Integer code, String details, Instant maintenant)` : `cible` = `DONE_OK` ou `DONE_KO` ; CAS `RUNNING` (+ tentative) ; pose `fin`, `code`, `details` ; rend la place K8S ; retire `runProd` et la prise ; réinscrit la production dans `aEvaluer` (score 0) ; événement.
- `ResultatTransition planifierRetry(long productionId, long runId, int tentative, Integer code, String details, Instant maintenant, Instant prochainEssai)` : CAS `RUNNING` + tentative → `PENDING`, `prochainEssai`, entrée d'échéance ; mêmes effets de bord que `terminer`, sans réinscrire la production.
- `int relancerRetries(Instant maintenant, int n)` : retire les échéances `retry:` dues, remet chaque run `PENDING` (avec `prochainEssai`) dans sa file à son rang d'origine, pose `pretLe`.
- `OptionalLong productionDuRun(long runId)` ; `boolean referencerSiRunning(long productionId, long runId, String sortie)`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `terminerPasseDoneOkEtPoseLesChamps`, `terminerSansTentativeConclutLeRunRunning` ;
  - `terminerUneTentativePerimeeEstPerdue` (tentative 2 attendue, run à 1 → `PERDUE`, run inchangé) ;
  - `terminerDeuxFoisLaMemeFinEstPerdueLaSeconde` ;
  - `terminerUnRunAbortedEstPerdu` ;
  - `terminerRendLaPlaceK8s` (compteur à 0 après les fins de deux runs K8S) ;
  - `terminerReinscritLaProductionAEvaluer` (après `evaluee`, `aEvaluer` la contient de nouveau) ;
  - `terminerRefuseUnDetailsTropLong` (borne, `IllegalArgumentException`) ;
  - `retryRemetLeRunPendingSansLeMettreEnFile` (statut `PENDING`, tentative conservée, absent de la file) ;
  - `relancerRetriesNeRemetQuApresEcheance` (avant : 0 ; après : 1, le run est dans la file, une seconde passe : 0) ;
  - `retryPerimeEstPerdu` ;
  - `correspondanceRunProductionSeulementPendantRunning` (`productionDuRun` : vide avant le démarrage, présente `RUNNING`, vide après fin, retry et remise) ;
  - `referencerSiRunningSeulementRunning`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC (compilation).
- [ ] **Étape 3 :** implémenter les deux magasins et les scripts.
- [ ] **Étape 4 :** `MagasinMemoireTest`, puis `MagasinRedisTest` sur le Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): fins, retries planifiés et correspondance run-production dans le magasin (#219)`.

### Task 2: Magasin : clôture, production en erreur et prises périmées

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `src/main/resources/redis/demarrer.lua` (production `RUNNING`, retire la prise), `src/main/resources/redis/prendre.lua` (inscrit la prise), `src/main/resources/redis/remettre.lua` (retire la prise), `scheduler/SchedulerProperties.java` et `application.properties` (`prise-perimee-ms`).
- Créer : `src/main/resources/redis/cloturer.lua`, `src/main/resources/redis/reprendre.lua`.
- Tests : `execution/ContratMagasinExecutions.java`, `ConfigurationParDefautTest`.

**Interfaces produites :**
- `boolean cloturer(long productionId, ProductionStatus cible, Instant maintenant)` : voir décision 5 ; renvoie faux si un run est actif ou si la production est déjà close.
- `boolean marquerEnErreur(long productionId, String message)` (le premier message est conservé) et `boolean enErreur(long productionId)`.
- `int reprendrePrisesPerimees(Instant maintenant, long delaiMs, int n)` ; `prendre(..., Instant maintenant)` (la signature sans instant reste, par défaut l'instant courant).
- `Flux` : `app0000:archive` reçoit `production <id>` ; lecture de test `List<Long> aArchiver()`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `demarrerPasseLaProductionEnRunning` ;
  - `cloturerRefuseTantQuUnRunEstActif` ; `cloturerPasseLaProductionEtLaRetireDesActives` (`chaineActive` faux, absente de `aEvaluer`, présente dans `aArchiver`) ; `cloturerDeuxFoisEstRefuse` ;
  - `marquerEnErreurConserveLePremierMessage` ;
  - `priseNonDemarreeRedevientPrenableApresLeDelai` (prise, délai non atteint : 0 ; délai atteint : 1, jeton retiré, run dans la file) ;
  - `priseDemarreeNEstJamaisReprise` ; `priseK8sReprisRendLeCompteur`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='MagasinMemoireTest,ConfigurationParDefautTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** tests mémoire, puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): clôture des productions, erreur d'application et reprise des prises périmées (#219)`.

### Task 3: Magasin : démarrage par lot sur connexions dédiées

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java`, `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java`, `scheduler/SchedulerProperties.java` et `application.properties` (`wait-connexions`).
- Tests : `execution/ContratMagasinExecutions.java`, `execution/MagasinRedisTest.java`.

**Interfaces produites :**
- `List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant)` : un résultat par prise, dans l'ordre ; un seul `WAIT` pour le lot ; `demarrer` devient une méthode par défaut (lot d'une prise).
- `MagasinRedis` : ensemble de connexions dédiées au démarrage (bornées par `scheduler.moteur.wait-connexions`) ; le script et le `WAIT` partent de la même connexion.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - contrat : `demarrerLotRenvoieUnResultatParPriseDansLOrdre`, `demarrerLotUnePriseEnConflitEstPerdue` (jeton faux : `PERDU`, les autres `DEMARRE`), `demarrerLotNonAcquitteRemetToutLeLot` (magasin non acquitté : toutes `NON_ACQUITTE`, tous `PENDING` dans la file, tentatives inchangées) ;
  - `MagasinRedisTest` : `waitDUnLotSansReplicaRemetToutLeLot`, `demarragesConcurrentsSurConnexionsDedieesNeSeBloquentPas` (8 fils démarrent chacun un lot avec `wait-connexions=2` : tous aboutissent, aucun blocage), `connexionFermeeNEstPasRendue`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** tests mémoire, puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): démarrage par lot et WAIT sur connexions dédiées (#219)`.

### Task 4: Configuration de fin, GardeRedis et aiguillage de RunStateService

**Fichiers :**
- Modifier : `execution/moteur/SourceConfiguration.java`, `SourceConfigurationPostgres.java`, `GardeRedis.java`, `scheduler/run/RunStateService.java`, `execution/moteur/MoteurRedis.java` (retrait de `memoriser`).
- Tests : `SourceConfigurationTest`, `GardeRedisTest`.

**Interfaces produites :**
- `SourceConfiguration` : `record Fin(int retries, int delaiSecondes, boolean propagerErreur)` et `Fin fin(long jobId)` (cache avec la priorité) ; `String payload(long jobId)` (porte, jamais copié dans le magasin) ; `String messageErreur(EtatProduction, EtatRun)` (rendu, secrets masqués, borné ; `IllegalArgumentException` ou `UnknownVariableException` si illisible).
- `GardeRedis` : `terminer(Long runId, Integer tentative, RunStatus statut, Integer code, String details)` ; `echouer(Long runId, Integer tentative, Integer code, String details)` (retry ou `DONE_KO`) ; `terminerLot(List<FinDeRun>)` ; `referencer(Long runId, String sortie)` ; suppression de `memoriser`.
- `RunStateService` : les méthodes de fin et `referencerSiRunning` délèguent à la garde, avant tout accès au dépôt.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `SourceConfigurationTest#finDuJob` (retries, délai, propagation ; défauts 0 / 60 / vrai), `#payloadDUnePorte`, `#messageErreurRenduEtMasque` (variable résolue, valeur secrète masquée, variable inconnue refusée) ;
  - `GardeRedisTest#succesConclutLeRunSansEcrireEnBase`, `#echecSansRetryEstDoneKo`, `#echecAvecRetryPlanifieUnNouvelEssai` (tentative 1, `retryCount` 2 → `PENDING`, échéance ; tentative 3 → `DONE_KO`), `#finDUneTentativePerimeeIgnoree` (`markTerminalTentative` avec une autre tentative : le run reste `RUNNING`), `#lotConclutLesRunsRunningSeulement`, `#runInconnuCompteLaFinNonTraitee`, `#referencerSiRunning`, `#k8sRendLaPlace` ;
  - `finNonTraiteeNEcritRienEnBase` remplacé par le cas d'un run inconnu.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='SourceConfigurationTest,GardeRedisTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** mêmes tests + `RunStateServiceTest` et `ConfigurationParDefautTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): fins des runs en mode redis (CAS sur la tentative, retry) (#219)`.

### Task 5: MoteurRedis : évaluation événementielle, propagation, portes, clôture

**Fichiers :**
- Modifier : `execution/moteur/MoteurRedis.java`.
- Tests : `execution/moteur/MoteurRedisTest.java`, `execution/moteur/MoteurRedisFinsTest.java` (Spring, mode redis, magasin mémoire, vrais jobs SIMULE).

**Interfaces produites :**
- `MoteurRedis.cycle()` : `relancerRetries`, `reprendrePrisesPerimees`, `evaluer()`, puis par type : prise, `demarrerLot`, lancement.
- `evaluer()` : décision 4 ; renvoie le nombre de runs préparés ; clôture les productions terminées.

- [ ] **Étape 1 : tests**, qui doivent échouer (magasin mémoire, exécuteur de test) :
  - `finDUnPrerequisReveilleLesSuccesseurs` : A → B ; A fini par le moteur (`terminer`) puis `cycle()` : B `PENDING` et lancé, sans rien d'autre ;
  - `aucuneFamineAuDelaDe500Productions` : 600 productions dont 550 attendent des runs `RUNNING` ; la 600e est évaluée dans le cycle ;
  - `echecDUnPrerequisSkippeLAvalSiSucces` (condition `ON_SUCCESS`, `SKIPPED`) et `echecDeclencheLAvalSiEchec` (`ON_FAILURE`) ; `ALWAYS` ;
  - `porteEtVraieDoneOk`, `porteOuFausseSkippee`, `porteArriteInvalideDoneKo`, `porteNonInverse` ;
  - `erreurApplicationMarqueLaProductionPuisDoneOk` et `erreurApplicationNonSatisfaiteSkippee` ;
  - `clotureDoneOkQuandTousLesRunsSontTermines`, `clotureDoneKoSiUnRunPropageSonEchec`, `clotureDoneOkSiLEchecNePropagePas`, `clotureDoneKoSiProductionEnErreur`, `aucuneClotureAvecUnRunActif` ;
  - `retryRelanceApresLEcheance` : échec, `PENDING`, horloge avancée, `cycle()` → relancé, tentative 2 ;
  - `runPrisNonDemarreEstRepris` : prise sans démarrage, délai dépassé → relancé ;
  - `demarrageParLotUnSeulWait` (un lot de 7 : 7 lancés, magasin non acquitté : aucun lancé, tous `PENDING`) ;
  - `MoteurRedisFinsTest#unJobSimuleSeTermineEtLaProductionSeCloture` : vrai `SimuleExecutor` de durée courte, fin par `GardeRedis`, production `DONE_OK` dans le magasin, aucune ligne dans `run`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='MoteurRedisTest,MoteurRedisFinsTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** tests du lot et `MoteurRedisSimuleTest`, `CreationRedisTest`, `GardeRedisTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): avancement par événement, propagation, portes et clôture en mode redis (#219)`.

### Task 6: Vérifications finales

**Fichiers :** `CLAUDE.md` (paragraphe du moteur Redis), rapport.

- [ ] **Étape 1 :** Redis d'essai : `MagasinRedisTest` complet, puis arrêt du `port-forward`.
- [ ] **Étape 2 :** `mvn -q -o test` en entier ; rejouer seul tout échec connu pour instable.
- [ ] **Étape 3 :** relecture indépendante (`code-review`, niveau high), corrections, nouveau `mvn test` complet si le correctif touche autre chose que des tests ciblés.
- [ ] **Étape 4 :** commit `docs(moteur): lot 5 dans CLAUDE.md (#219)`.

## Reste explicitement hors du lot

Alertes (`AlertService`) et mesure de fin SLA en mode redis (lectures : lot 10 ; panne : lot 14), échéances de timeout, délai global, dépassements et orphelins (lot 6), barrière des liens et sous-chaînes (lot 7), ressources (lot 8), agents (lot 13), archiveur (lot 9, lit le flux `archive` alimenté ici).
