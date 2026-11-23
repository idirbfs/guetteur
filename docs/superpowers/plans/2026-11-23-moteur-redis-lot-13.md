# Moteur Redis, lot 13 : agents d'exécution (#227), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, `RemiseDesRuns`, `ResultatsAgent` et la supervision des agents travaillent sur le magasin d'exécution : remise `PENDING → RUNNING` commitée (et acquittée par `WAIT`) avant tout `LANCER`, renvoi du même `lancementId` après 60 s sans `RECU`, `FINI` idempotent et toujours acquitté, attente indéfinie d'un agent hors ligne, `ARRETER` après commit. Les tables d'agents (agent, jetons, ordres en attente, paquets) restent dans postgres : seuls les **runs** vivent dans le magasin.

**Architecture :**
- Nouveau port `MagasinAgents` (paquet `execution`), implémenté par `MagasinMemoire` et `MagasinRedis` (même objet que `MagasinExecutions` : un script peut toucher le hash du run, la file, l'ensemble des runs en cours de l'agent et le flux d'événements). Scripts nouveaux (aucun script existant n'est modifié) : `preparer-agent`, `prets-agent`, `remettre-agent`, `annuler-remise-agent`, `en-cours-agent`, `sans-recu-agent`, `recu-agent`, `renvoi-agent`, `demarrage-agent`.
- Nouveau composant `GardeAgentsRedis` (paquet `execution.moteur`, mode redis seulement) : logique des agents sur le magasin, appelée par `RunStateService` (remise, accusés, résultats : même aiguillage que `GardeRedis`), par `RemiseDesRuns` / `ResultatsAgent` (lecture des runs prêts, des runs à renvoyer, d'un lancement) et par la supervision (comptes de runs).
- `MoteurRedis` met un run `AGENT` prêt dans la file **de son agent** (au lieu de `PENDING` sans file) et réveille la remise.
- Les entités `Run` passées à la remise sont celles de `SourceConfiguration.construireRun` (non persistées), complétées du lancement.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 5).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.1 (champs `lancementId`, `agent`, `remisLe`, `recuLe`), §7. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 13. Plans précédents : lots 4 et 5.

## Contraintes globales

- Mode `postgres` inchangé (aucun bean de redis, `RunStateService`, `RemiseDesRuns`, `ResultatsAgent`, supervision gardent leur code : chaque aiguillage ne s'active que si `GardeAgentsRedis` est présent). Les tests d'agents existants restent verts.
- Règles de CLAUDE.md : ordre de verrous **chaîne → agent → runs** (la remise verrouille la ligne `agent` en base AVANT le script du magasin), jamais un run puis l'agent ; aucun envoi WebSocket ni événement dans une transaction ; le jeton d'agent n'est jamais écrit (ni clé Redis, ni journal, ni audit) ; les variables du `LANCER` (secrets possibles) ne vont jamais dans le magasin.
- Aucune clé Redis ne contient de secret, de `taskPayload` ni de sortie brute : `details` est masqué et borné à `EtatRun.DETAILS_MAX`.
- Aucun nouveau réglage : la durée de vie de l'index `lancementId -> run` (7 jours) est un contrat, constante `MagasinAgents.LANCEMENT_TTL_SECONDES`.
- Français dans le code, les commentaires et les messages.

## Décisions de conception

1. **Une file par agent.** `app0000:pret:AGENT:<agentId>` (zset, même score que les autres files : priorité puis ancienneté). Le moteur y met le run au passage `WAITING → PENDING` (`agentCible` écrit dans le hash). Un retry échu (`relancer.lua`, inchangé) remet le run dans la file de son TYPE `app0000:pret:AGENT` ; le script `prets-agent` **ventile** les premières entrées de cette file commune vers les files d'agent (atomiquement, par `agentCible`) avant de lire celle de l'agent. Une entrée périmée (run plus `PENDING`, ou autre agent) est retirée.
2. **Remise = un script, puis `WAIT`.** `remettre-agent` : relit les runs en cours de l'agent (ensemble `app0000:agent:<id>:enCours`, nettoyé des membres qui ne sont plus `RUNNING` pour cet agent : aucun script de fin n'est modifié), calcule les places (`runsMax` − en cours), puis pour chaque demande `(production, run, lancementId)` : CAS `PENDING` + `agentCible` + pas de `prochainEssai` → `RUNNING`, `tentative + 1`, `debut`, `lancementId`, `agent`, `remisLe` (ms), `recuLe` vidé, retiré des files, ajouté à `enCours` et à `runProd`, index `app0000:lancement:<id>` (TTL 7 j), production `PENDING → RUNNING`, événement `RUNNING`. Le lot est acquitté par UN `WAIT` sur la même connexion dédiée que le démarrage des autres types ; non acquitté : `annuler-remise-agent` remet chaque run `PENDING` (tentative − 1, lancement effacé, de nouveau dans la file de l'agent) et rien n'est envoyé.
3. **Suspension et `runs_max`.** Lus en base sous `agentRepository.lockById` (transaction REQUIRES_NEW de `RunStateService.remettreAgentLot`), comme en mode postgres ; le script re-vérifie les places.
4. **Accusés et renvoi.** `RECU` et renvoi sont des CAS (`recu-agent`, `renvoi-agent`) sur le `lancementId` figé dans le hash : un seul renvoi par fenêtre de 60 s, aucun renvoi après `RECU`. `DEMARRE` pose `debut` (heure corrigée) et la référence `pid:<n>` seulement si le run est `RUNNING` sous ce lancement.
5. **`FINI`.** `GardeAgentsRedis.terminerAgent/echecAgent` : retrouve (production, run) par l'index du lancement, exige `RUNNING` **sous ce lancement**, puis `MagasinExecutions.terminer` / `planifierRetry` avec CAS sur la tentative lue (un retry relancé entre-temps a une autre tentative : la fin est ignorée). Fin = heure corrigée de l'agent. Même décision de retry que `GardeRedis.echouer` (`tentative < 1 + retryCount`). L'`ACQUITTE` reste toujours renvoyé par `ResultatsAgent`.
6. **Run en échec avant remise** (payload illisible) : `PENDING → DONE_KO` par `transition`, puis la production est réinscrite à évaluer.
7. **`ARRETER`.** `AgentExecutor.abort(run)` retrouve le lancement dans le magasin quand l'entité n'en porte pas (run construit par `construireRun`) ; l'envoi reste après commit (ou immédiat hors transaction), sinon ordre dans `agent_ordre_en_attente`. Le passage `ABORTED` lui-même (opérateur) est le lot 12 ; le rejeu des arrêts perdus (`rejouerArretsPerdus`) lit l'index du lancement.
8. **Supervision et métriques.** Runs `RUNNING` d'un agent (`compterRemisNonTermines`, limite `runs_max`, métriques, surveillance) = `enCoursDeLAgent` ; en attente = taille de sa file ; l'agent ne peut être supprimé tant que le magasin OU l'historique postgres le cite. Les vues détaillées d'un agent (runs actifs et terminés) sont des lectures : lot 10.
9. **Hors périmètre.** Remise « à l'heure » et préparation anticipée des étapes de tête `WAITING` (requêtes SQL sur la table `run`, créneaux anticipés) : sans objet en mode redis (une production n'est évaluée qu'à son créneau). Réveil par le temps réel (lot 11) : le moteur réveille la remise lui-même, la relecture de 5 s couvre les agents connectés à une autre réplique. Jetons de ressources d'un run `AGENT` : lot 8 (le run reste `PENDING` sans file, comme avant).

## Points de vigilance pour la relecture

1. **Pas de `LANCER` sans remise acquittée** : script, puis `WAIT`, puis envoi ; non acquitté = run `PENDING` de nouveau en file, rien d'envoyé.
2. **Jamais deux remises du même run** : deux fils ou deux répliques ne produisent qu'un `lancementId` (CAS `PENDING` dans le script) ; un run `RUNNING` ne reçoit jamais de nouveau `lancementId`.
3. **`runs_max`** jamais dépassé, même avec deux remises concurrentes (le décompte est dans le script).
4. **`FINI` périmé** (ancien lancement, run arrêté, fin rejouée) ne change rien et est acquitté.
5. **Agent hors ligne** : aucun run échoué ni repris ; les runs restent `PENDING` dans sa file ou `RUNNING` sous son lancement.
6. **Aucune écriture dans la table `run`**, aucun secret dans une clé.

---

### Task 1: Magasin : file d'agent, remise, accusés (port `MagasinAgents`)

**Fichiers :**
- Créer : `execution/MagasinAgents.java` ; `src/main/resources/redis/{preparer-agent,prets-agent,remettre-agent,annuler-remise-agent,en-cours-agent,sans-recu-agent,recu-agent,renvoi-agent,demarrage-agent}.lua`.
- Modifier : `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java` (`implements MagasinExecutions, MagasinAgents`, bloc de méthodes ajouté en fin de classe).
- Tests : `execution/ContratMagasinAgents.java`, `MagasinMemoireAgentsTest`, `MagasinRedisAgentsTest` (Redis d'essai).

**Interface produite :** `preparerPourAgent`, `pretsPourAgent`, `remettreAgentLot` (runs remis ; WAIT et annulation inclus côté Redis), `enCoursDeLAgent`, `enAttenteDeLAgent`, `lancement`, `runDuLancement`, `remisSansRecu`, `marquerRecu`, `marquerRenvoi`, `demarrageAgent`.

- [ ] **Étape 1 : contrat**, qui doit échouer (compilation) :
  - `preparerPourAgentMetLeRunDansSaFile` ; `retryEchuEstVentileVersLaFileDeSonAgent` (échec avec retry puis `relancerRetries` : le run sort de `pretsPourAgent` du bon agent seulement) ;
  - `remettreAgentPoseLeLancementEtPasseRunning` (statut, tentative + 1, `lancement` complet, production `RUNNING`, `productionDuRun`, retiré de la file, `enCours` = 1) ;
  - `remettreAgentRespecteRunsMax` ; `deuxRemisesConcurrentesNEnvoientQuUnLancement` (fils concurrents, un seul résultat non vide) ;
  - `remettreAgentIgnoreUnRunQuiNEstPlusPending` ;
  - `enCoursNeCompteQueLesRunsRunningDeLAgent` (un run terminé n'est plus compté) ;
  - `recuNEstPoseQuUneFoisEtParLAgentDuLancement` ; `renvoiUneSeuleFoisParFenetre` ; `remisSansRecuListeLesBons` ;
  - `demarrageAgentPoseDebutEtSortieSiRunningSousCeLancement` ;
  - `annulerUneRemiseRemetLeRunEnFile` (mémoire : non-acquittement simulé).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=MagasinMemoireAgentsTest -Dsurefire.forkCount=1` → ÉCHEC.
- [ ] **Étape 3 :** implémenter la mémoire, puis les scripts et `MagasinRedis`.
- [ ] **Étape 4 :** tests mémoire, puis `MagasinRedisAgentsTest` sur le Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): file d'agent, remise et accusés dans le magasin (#227)`.

### Task 2: GardeAgentsRedis, moteur et aiguillage de RunStateService

**Fichiers :**
- Créer : `execution/moteur/GardeAgentsRedis.java`.
- Modifier : `execution/moteur/SourceConfiguration.java` (`agentDuJob`, défaut `null`), `SourceConfigurationPostgres.java`, `MoteurRedis.java` (run `AGENT` dans la file de l'agent), `scheduler/run/RunStateService.java` (aiguillage : `remettreAgent`, `remettreAgentLot`, `echecAvantRemise`, `marquerRecu`, `marquerRenvoi`, `terminerAgent`, `echecAgent`, `demarrageAgent`).
- Tests : `execution/moteur/GardeAgentsRedisTest.java`, `MoteurRedisTest` (run AGENT).

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `moteurMetUnRunAgentDansLaFileDeSonAgent` ;
  - `remiseParLotEstCommitteeAvantEnvoi` (résultat = runs remis, statut `RUNNING` dans le magasin, aucune ligne dans `run`) ; `agentSuspenduNeRecoitRien` ; `remiseNonAcquitteeNEnvoieRienEtRemetEnFile` ;
  - `finiAppliqueSeulementSousLeBonLancement` (bon lancement : `DONE_OK` ; ancien lancement après retry, run arrêté, fin rejouée : `false`) ; `echecAvecRetryPlanifieUnNouvelEssai` ; `echecSansRetryEstDoneKo` ; `finUtiliseLHeureCorrigee` ;
  - `runEnEchecAvantRemiseEstDoneKo` ; `accusesEtRenvoi`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='GardeAgentsRedisTest,MoteurRedisTest' -Dsurefire.forkCount=1` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** mêmes tests + `GardeRedisTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): garde des agents en mode redis et aiguillage de RunStateService (#227)`.

### Task 3: RemiseDesRuns, ResultatsAgent, supervision et ARRETER

**Fichiers :**
- Modifier : `agent/RemiseDesRuns.java`, `agent/ResultatsAgent.java`, `agent/SupervisionAgents.java`, `agent/SupervisionOrdre.java`, `agent/AgentService.java`, `agent/MetriquesAgents.java`, `agent/SurveillanceAgents.java`, `scheduler/run/executors/AgentExecutor.java` (injection de champ optionnelle de `GardeAgentsRedis`, un test `if (redis != null)` par accès aux runs).
- Tests : `AgentRedisTest` (vrai serveur, `FauxAgent`, magasin mémoire) : remise, renvoi après 60 s, `RECU`, `FINI` idempotent et acquitté, retry, hors ligne, suspension, `runs_max`, `ARRETER`, reconnexion avec résultats rejoués, supervision (désactiver refusé avec runs en cours).

- [ ] **Étape 1 : tests**, qui doivent échouer.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=AgentRedisTest -Dsurefire.forkCount=1` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** `AgentRedisTest` + les tests d'agents du mode postgres (`Agent*Test`, `SurveillanceAgentsTest`, `JobAgentTest`) → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(agents): remise, résultats et supervision sur le magasin en mode redis (#227)`.

### Task 4: Redis réel, documentation, vérification finale

- [ ] **Étape 1 :** `MagasinRedisAgentsTest` et une variante d'`AgentRedisTest` sur le Redis d'essai (`-Dtest.redis.url=redis://127.0.0.1:16388/7`, `wait-replicas=0`).
- [ ] **Étape 2 :** paragraphe « Moteur Redis » de `CLAUDE.md` : ajout court (agents).
- [ ] **Étape 3 :** `mvn test` complet ; relecture indépendante (code-review, niveau high) ; corrections ; nouveau passage.
- [ ] **Étape 4 :** commit `docs(moteur): lot 13 dans CLAUDE.md (#227)`.
