# Agents d'exécution distants — plan back (APP0000)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** le back sait déclarer des agents, les accepter en WebSocket, leur remettre les runs `AGENT` sans double exécution, appliquer leurs résultats (y compris après une coupure), et les superviser.

**Architecture :** paquet `com.homelab.app.agent`. La base est la seule vérité : un run `AGENT` reste `PENDING` jusqu'à sa remise par la réplique qui tient la session de l'agent (CAS `PENDING → RUNNING`, puis `LANCER`) ; les résultats passent par `RunStateService`. Le temps réel UI existant suit tout seul les CAS.

**Tech Stack :** Java 21, Spring Boot 3.4 (`spring-boot-starter-websocket` déjà présent), JPA, Flyway, JUnit 5, `StandardWebSocketClient` (client Tomcat) pour les tests.

**Spec :** `docs/superpowers/specs/2026-11-14-agents-distants-design.md` (§5, §7, §8 surtout). Plans frères : `2026-11-14-agents-distants-agent.md` (dépôt agent), `2026-11-14-agents-distants-ui.md` (front).

## Global Constraints

- Migration unique **`V13__agents.sql`** (contenu du §8.1 de la spec, plus les colonnes `run.agent_id`, `run.remis_le`, `run.recu_le`), SQL valide H2 `MODE=PostgreSQL` et PostgreSQL ; `PostgresMigrationsTest` doit rester vert.
- Contrôleurs sur `{"/api/v1/agents", "/api/agents"}` ; WebSocket sur `"/api/v1/agents/connexion"` et `"/api/agents/connexion"`.
- Transitions de run uniquement par `RunStateService` (CAS, `REQUIRES_NEW`), jamais dans une transaction englobante.
- **Jamais** le jeton ni son empreinte dans l'audit, les journaux, les réponses (sauf la réponse de création / régénération), l'instantané `chain_version`.
- Jeton : 32 octets `SecureRandom`, base64url sans remplissage ; stocké en SHA-256 hex (`jeton_empreinte`) ; comparaison par empreinte.
- `protocole` supporté : **1**. Battement agent : **10 s** ; hors ligne si dernier contact > **30 s** ; écriture de `dernier_contact` en base à **chaque battement** ; ping serveur toutes les **20 s** ; renvoi d'un `LANCER` sans `RECU` après **60 s** ; relecture filet toutes les **5 s** ; `runs_max` défaut **10** ; `finSortie` ≤ **24 000** caractères ; alerte hors ligne après **2 min**.
- Activation : `scheduler.agents.enabled` (défaut `true`), propriétés sous `scheduler.agents.*` dans `SchedulerProperties`. Le profil de test met `scheduler.agents.enabled=true`.
- Sans Mockito (JDK 27 sur la machine de dev). Français partout.
- Format JSON des messages (partagé avec le plan agent, **à l'identique**) : objet avec `"type"` parmi `BONJOUR, BIENVENUE, REFUS, BATTEMENT, LANCER, RECU, DEMARRE, FINI, ACQUITTE, ARRETER, SUSPENSION` ; horodatages en ISO-8601 UTC (`Instant.toString()`) ; champs :
  - `BONJOUR {nom, version, protocole, java, os, hote, ts, enCours:[lancementId], resultats:[FINI…]}`
  - `BIENVENUE {runsMax, suspendu, battementSecondes}` · `REFUS {raison}`
  - `BATTEMENT {ts, runsEnCours}`
  - `LANCER {lancementId, runId, script, args:[…], variables:{…}, timeoutSeconds}`
  - `RECU {lancementId}` · `DEMARRE {lancementId, pid, ts}`
  - `FINI {lancementId, code, ts, finSortie, motif}` avec `motif` ∈ `null | REFUSE | INTERROMPU | DELAI | ARRETE`
  - `ACQUITTE {lancementId}` · `ARRETER {lancementId}` · `SUSPENSION {suspendu}`

## Review Focus

1. Deux remises concurrentes du même run (deux passes, deux répliques) : un seul `LANCER` part — test dans Task 6.
2. `FINI` reçu deux fois, ou `FINI` d'un ancien `lancementId` après une relance : un seul changement d'état, toujours un `ACQUITTE` — Task 7.
3. Agent hors ligne des heures avec un run `RUNNING` : ni le tick ni `reconcileOrphans` ne le touchent (horloge avancée de 10 h) — Task 6.
4. Agent reconnecté qui ne connaît pas un `lancementId` déjà `RUNNING` côté serveur depuis > 60 s sans `RECU` : renvoi du **même** `lancementId` — Task 6.
5. Jeton régénéré pendant qu'une session est ouverte : la session est fermée, l'ancien jeton refusé (401) — Task 5.

---

### Task 1 : Schéma, entités, type de job

**Files :**
- Create : `src/main/resources/db/migration/V13__agents.sql`, `src/main/java/com/homelab/app/domain/Agent.java`, `src/main/java/com/homelab/app/domain/AgentOrdreEnAttente.java`, `src/main/java/com/homelab/app/repository/AgentRepository.java`, `src/main/java/com/homelab/app/repository/AgentOrdreEnAttenteRepository.java`
- Modify : `domain/JobType.java` (ajout `AGENT`), `domain/Job.java` (`@ManyToOne(fetch = LAZY) Agent agent`, colonne `agent_id`), `domain/Run.java` (`lancementId`, `@ManyToOne(fetch = LAZY) Agent agent`, `remisLe`, `recuLe`), `repository/RunRepository.java`
- Test : `src/test/java/com/homelab/app/AgentSchemaTest.java`

**Interfaces :**
- Produces : `Agent` (getters/setters pour toutes les colonnes du §8.1 ; `Instant` pour les horodatages) ; `AgentRepository.findByJetonEmpreinte(String) : Optional<Agent>`, `findByNom(String)`, `lockById(Long)` (`PESSIMISTIC_WRITE`) ; `AgentOrdreEnAttenteRepository.findByAgentIdOrderById(Long)` ; `RunRepository.findByLancementId(String) : Optional<Run>` ; `RunRepository.pendingsPourAgent(Long agentId, Instant now) : List<Run>` (runs `PENDING`, job de type `AGENT`, `job.agent.id = agentId`, `nextAttemptAt` nul ou ≤ now, production `RUNNING`, tri par id, job et production chargés) ; `RunRepository.compterRunningDeLAgent(Long agentId) : long` (sur `run.agent`) ; `RunRepository.remisSansRecu(Long agentId, Instant avant) : List<Run>` (`RUNNING`, `run.agent.id`, `recuLe` nul, `remisLe < avant`).

- [ ] **Step 1 : test rouge** — `AgentSchemaTest.unAgentSePersisteEtSeRetrouveParEmpreinte` (sauver, `findByJetonEmpreinte` le rend), `unJobAgentReferenceSonAgent` (job `AGENT` avec agent, relu avec `getAgent().getNom()`), `deuxRunsNePeuventPartagerUnLancementId` (second `saveAndFlush` ⇒ `DataIntegrityViolationException`), `pendingsPourAgentIgnoreLesRetriesDifferesEtLesAutresAgents`.
- [ ] **Step 2 :** `mvn test -Dtest=AgentSchemaTest` ⇒ échec de compilation.
- [ ] **Step 3 :** migration + entités + requêtes ci-dessus.
- [ ] **Step 4 :** `mvn test -Dtest='AgentSchemaTest,PostgresMigrationsTest'` ⇒ PASS.
- [ ] **Step 5 :** commit `feat(agents): schéma V13, entité Agent, type de job AGENT`.

### Task 2 : Service et API des agents

**Files :**
- Create : `agent/AgentService.java`, `agent/EtatAgent.java` (enum `JAMAIS_VU, SUSPENDU, INCOMPATIBLE, HORS_LIGNE, A_SURVEILLER, EN_LIGNE`), `agent/Jetons.java`, `web/AgentController.java`
- Modify : `config/SchedulerProperties.java` (classe imbriquée `Agents` : `enabled`, `protocole=1`, `battementSecondes=10`, `horsLigneSecondes=30`, `runsMaxParDefaut=10`, `renvoiSecondes=60`, `relectureMs=5000`, `alerteHorsLigneSecondes=120`)
- Test : `src/test/java/com/homelab/app/AgentApiTest.java`, `src/test/java/com/homelab/app/EtatAgentTest.java`

**Interfaces :**
- Produces :
  - `Jetons.nouveau() : String`, `Jetons.empreinte(String jeton) : String`
  - `AgentService.creer(String nom, String description, Integer runsMax, String who) : AgentCree` (record `AgentCree(Agent agent, String jeton)`), `regenererJeton(Long id, String who) : AgentCree`, `suspendre(Long id, String who)`, `reprendre(Long id, String who)`, `modifier(Long id, String description, Integer runsMax, String who)`, `supprimer(Long id, String who)` (409 si un job le référence), `etat(Agent a, String plusHauteVersion, long runsEnCours) : EtatAgent`, `plusHauteVersion() : String` (comparaison numérique par segments, `1.10.0 > 1.9.0`)
  - `AgentController` : `GET` → `List<AgentView>`, `GET /{id}` → `AgentDetail` (vue + runs `RUNNING`/`PENDING` + 20 derniers runs terminés), `POST` (`{nom, description, runsMax}`) → `AgentCreeView {agent, jeton}` 201, `PUT /{id}`, `POST /{id}/suspendre`, `POST /{id}/reprendre`, `POST /{id}/jeton` → `AgentCreeView`, `DELETE /{id}` 204
  - `AgentView(Long id, String nom, String description, EtatAgent etat, boolean suspendu, boolean enLigne, String version, Integer protocole, String hote, String os, String java, Instant dernierContact, Instant connecteDepuis, long runsEnCours, int runsMax, long runsEnAttente)`
  - Événement de suspension pour la Task 5 : `AgentService` publie `AgentSuspensionChangee(Long agentId, boolean suspendu)` (Spring `ApplicationEvent`, après commit) et `AgentJetonRegenere(Long agentId)`.
- Consumes : `AuditService.record(action, "agent " + nom, who, details)` ; `AppAuth.assertAdmin()` sur les écritures, `assertOperator()` sur suspendre/reprendre (comme les routes voisines).

- [ ] **Step 1 : tests rouges** —
  - `AgentApiTest.laCreationRendLeJetonUneSeuleFois` : `POST` ⇒ 201, `jeton` non vide, `GET /{id}` ne contient ni `jeton` ni `empreinte` (assertion sur le JSON brut : `doesNotContain(jeton)`), et l'audit `CREATE_AGENT` ne contient pas le jeton.
  - `nomEnDoubleRefuse409`, `suppressionDUnAgentReferenceParUnJobRefusee409`, `regenererChangeLEmpreinte`, `suspendreEtReprendreSontAudites` (actions `SUSPEND_AGENT`, `RESUME_AGENT`, cible `agent <nom>`), `routesSousLesDeuxPrefixes`.
  - `EtatAgentTest` : un test par ligne du tableau §8.3 (jamais vu ; suspendu prioritaire même hors ligne ; incompatible ; hors ligne à 31 s ; à surveiller si version `1.1.0` < `1.2.0` ; à surveiller si runs = max ; en ligne).
- [ ] **Step 2 :** `mvn test -Dtest='AgentApiTest,EtatAgentTest'` ⇒ FAIL.
- [ ] **Step 3 :** implémenter. `INCOMPATIBLE` ⇔ `protocole` connu ≠ `scheduler.agents.protocole`.
- [ ] **Step 4 :** PASS.
- [ ] **Step 5 :** commit `feat(agents): déclaration des agents, jeton, suspension, état`.

### Task 3 : Jobs AGENT (API, conception, instantané)

**Files :**
- Modify : `web/JobController.java` (`JobRequest` : ajout **en dernier** de `Long agentId` ; `appliquerA` règle l'agent), les 3 constructions positionnelles de `JobRequest` dans `src/`, `scheduler/ChainSnapshotService.java` (`job(...)` : `m.put("agent", nom ou null)`), `scheduler/ChangementsDePublication.java` (`EtatJob` + champ `agent` comparé par nom), `scheduler/ReconstructeurDeConception.java` (agent restitué)
- Create : `agent/ValidationJobAgent.java`
- Test : `src/test/java/com/homelab/app/JobAgentTest.java`

**Interfaces :**
- Produces : `ValidationJobAgent.probleme(JobType type, String taskPayload, Long agentId) : String` (null si valide) — règles : `AGENT` ⇒ `agentId` obligatoire et existant, payload JSON `{"script": chemin absolu non vide, "args": tableau de chaînes facultatif}` ; autre type ⇒ `agentId` doit être null. Appelée par `JobController` (400 avec le message) et par `ChainDesignValidator` (problème `{ref, field:"agentId", message}`).
- Le JSON d'un `Job` renvoyé par l'API expose `agentId` (pas l'entité).

- [ ] **Step 1 : tests rouges** — `JobAgentTest.creerUnJobAgentAvecScript`, `jobAgentSansAgentRefuse400`, `scriptRelatifRefuse400`, `agentSurUnJobShellRefuse400`, `publicationDeConceptionAvecJobAgent` (PUT `/chains/{id}/design` ⇒ 200, job relu avec `agentId`), `linstantaneContientLeNomDeLAgentSansJeton` (JSON de `chain_version` contient `"agent":"srv-test"` et pas l'empreinte).
- [ ] **Step 2 :** FAIL. **Step 3 :** implémenter. **Step 4 :** `mvn test -Dtest='JobAgentTest,ChainDesign*,ChainVersion*'` ⇒ PASS.
- [ ] **Step 5 :** commit `feat(agents): jobs AGENT dans l'API, la conception et l'instantané`.

### Task 4 : Messages du protocole

**Files :**
- Create : `agent/protocole/MessageAgent.java` (interface scellée + un `record` par type du format des Global Constraints), `agent/protocole/CodecMessages.java`
- Test : `src/test/java/com/homelab/app/CodecMessagesTest.java`

**Interfaces :**
- Produces : `CodecMessages.lire(String json) : MessageAgent` (type inconnu ou champ obligatoire absent ⇒ `MessageInvalide` runtime), `CodecMessages.ecrire(MessageAgent m) : String`. Records nommés comme les types : `Bonjour, Bienvenue, Refus, Battement, Lancer, Recu, Demarre, Fini, Acquitte, Arreter, Suspension` ; `Fini.motif` est une enum `Motif { REFUSE, INTERROMPU, DELAI, ARRETE }` nullable.

- [ ] **Step 1 : tests rouges** — aller-retour de chaque type ; `lancerNeJournaliseJamaisLesVariables` (`Lancer.toString()` masque `variables`) ; JSON de référence figé pour `BONJOUR` et `FINI` (chaîne littérale du test = contrat partagé avec le plan agent) ; type inconnu ⇒ `MessageInvalide`.
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest=CodecMessagesTest`).
- [ ] **Step 5 :** commit `feat(agents): messages du protocole agent (v1)`.

### Task 5 : Connexion WebSocket et sessions

**Files :**
- Create : `agent/AgentWebSocketConfig.java`, `agent/AuthentificationAgent.java` (`HandshakeInterceptor` : `Authorization: Bearer`), `agent/AgentWebSocketHandler.java`, `agent/AgentRegistry.java`, `agent/SessionAgent.java`
- Modify : `config/SecurityConfig.java` (les deux routes de connexion `permitAll` : l'authentification est celle de l'agent, pas OIDC)
- Test : `src/test/java/com/homelab/app/AgentConnexionTest.java` (`@SpringBootTest(webEnvironment = RANDOM_PORT)`), `src/test/java/com/homelab/app/FauxAgent.java` (client de test : `StandardWebSocketClient`, file des messages reçus, `envoyer(MessageAgent)`, `attendre(Class<T>, Duration) : T`)

**Interfaces :**
- Produces :
  - `AgentRegistry.session(Long agentId) : Optional<SessionAgent>`, `envoyer(Long agentId, MessageAgent m) : boolean` (faux si pas de session locale ou envoi en échec), `estConnecteIci(Long agentId) : boolean`, `agentsConnectesIci() : Set<Long>`, `nombre() : int`
  - En base à la connexion : `version, protocole, hote, os, java, replique_connectee = <id d'instance>, session_id, connecte_depuis, dernier_contact`. À la fermeture : `replique_connectee = NULL` **seulement si** `session_id` est encore le sien (UPDATE ciblé).
  - Identifiant d'instance : réutiliser celui de `LeaseService` / `RelaisOutbox` (même valeur).
- Comportement : jeton inconnu ⇒ 401 à la poignée de main ; `BONJOUR` protocole ≠ 1 ⇒ `REFUS{raison}` puis fermeture, version enregistrée (état `INCOMPATIBLE`) ; sinon `BIENVENUE{runsMax, suspendu, battementSecondes:10}` ; seconde connexion du même agent ⇒ la première est fermée ; `BATTEMENT` ⇒ `dernier_contact` (écrit à chaque battement, soit toutes les 10 s) ; `AgentSuspensionChangee` ⇒ `SUSPENSION` envoyé ; `AgentJetonRegenere` ⇒ session fermée ; ping WebSocket toutes les 20 s ; aucun message reçu depuis 45 s ⇒ session fermée.

- [ ] **Step 1 : tests rouges** — `jetonInconnuRefuse401`, `bonjourRecoitBienvenueEtLAgentPasseEnLigne` (`GET /api/v1/agents/{id}` ⇒ `enLigne=true`, version), `protocoleIncompatibleRecoitRefus`, `secondeConnexionRemplaceLaPremiere`, `deconnexionPasseHorsLigne`, `suspensionPousseeALAgentConnecte`, `jetonRegenereFermeLaSession` (Review Focus 5 : puis reconnexion avec l'ancien jeton ⇒ 401).
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest=AgentConnexionTest`).
- [ ] **Step 5 :** commit `feat(agents): connexion WebSocket des agents, sessions, battements`.

### Task 6 : Remise des runs (sans double exécution)

**Files :**
- Create : `scheduler/run/executors/AgentExecutor.java`, `agent/RemiseDesRuns.java`
- Modify : `scheduler/run/RunExecutor.java` (`default boolean remiseExterne() { return false; }`), `scheduler/run/RunScheduler.java` (branche `PENDING` : si `executor.remiseExterne()`, appeler `dispatch` puis `return false` sans relire le statut ; `reconcileOrphans` : `continue` pour `JobType.AGENT`), `scheduler/run/RunStateService.java` (`remettreAgent(Long runId, Long agentId, String lancementId) : boolean` — CAS `PENDING → RUNNING` qui pose aussi `lancement_id`, `agent_id`, `remis_le`, `started_at`, `attempt+1`, `nextAttemptAt=null`, en `REQUIRES_NEW`)
- Test : `src/test/java/com/homelab/app/AgentRemiseTest.java`

**Interfaces :**
- Produces :
  - `AgentExecutor` : `type() = AGENT`, `remiseExterne() = true`, `dispatch(run)` = `remise.signaler(agentIdDuJob)` (non bloquant, aucune requête), `abort(run)` (Task 8), `sondeParPoll() = false`.
  - `RemiseDesRuns.signaler(Long agentId)` (réveil coalescé, exécution sur un thread dédié `agents-remise`) ; `RemiseDesRuns.remettre(Long agentId) : int` (nombre de `LANCER` envoyés) : si l'agent est connecté ici, non suspendu : places = `runsMax − compterRunningDeLAgent` ; pour chaque `pendingsPourAgent` dans la limite : nouveau `lancementId` UUID, `remettreAgent` (CAS perdu ⇒ suivant), puis `Lancer` avec variables (`VariableService`, + `APP0000_RUN_ID`, `APP0000_JOB`, `APP0000_CHAINE`, `APP0000_DATE_PRODUCTION`) et `timeoutSeconds = job.timeoutSeconds` (défaut 3600). Envoi en échec ⇒ le run reste `RUNNING` (renvoyé plus tard).
  - `RemiseDesRuns.renvoyerNonRecus(Long agentId, Set<String> connusDeLAgent)` : pour `remisSansRecu(agentId, now − 60 s)` dont le `lancementId` n'est pas connu de l'agent ⇒ même `Lancer` renvoyé (même `lancementId`), `remis_le` mis à jour.
  - Appels : à `BONJOUR` (après application des résultats) `renvoyerNonRecus` puis `remettre` ; tâche planifiée toutes les `relectureMs` sur `agentsConnectesIci()` : `renvoyerNonRecus(…, connus = lancements RECU)` puis `remettre` ; `RECU` ⇒ `recu_le = now` (UPDATE ciblé sur `lancement_id`) ; `AgentSuspensionChangee(false)` ⇒ `signaler`.

- [ ] **Step 1 : tests rouges** (avec `FauxAgent`) —
  - `unRunAgentPretEstRemisEtPasseRunning` (run `RUNNING`, `agent_id` posé, `FauxAgent` reçoit `LANCER` avec `script`, `args`, `APP0000_RUN_ID`).
  - `deuxRemisesConcurrentesUnSeulLancer` (Review Focus 1 : deux threads appellent `remettre` sur le même agent ⇒ exactement un `LANCER` pour le run).
  - `runsMaxRespecte` (runs_max = 2, 5 runs prêts ⇒ 2 `LANCER`, les 3 autres `PENDING` ; un `FINI` ⇒ un nouveau `LANCER`).
  - `agentSuspenduNeRecoitRienPuisRecoitALaReprise`.
  - `agentHorsLigneLeRunResteRunningIndefiniment` (Review Focus 3 : `ClockService` avancé de 10 h, `Engine.tick()` + `reconcileOrphans()` ⇒ toujours `RUNNING`).
  - `reconnexionRenvoieLeMemeLancementIdNonRecu` (Review Focus 4 : remise sans `RECU`, déconnexion, horloge + 61 s, reconnexion avec `enCours=[]` ⇒ `LANCER` avec le même `lancementId`) ; et `pasDeRenvoiSiLAgentLeConnait` (`enCours=[id]`).
  - `changerLAgentDuJobNeDeplacePasUnRunRunning`.
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest='AgentRemiseTest,OrphanReconciliationTest,DispatchGuardTest,EngineFlowTest'`).
- [ ] **Step 5 :** commit `feat(agents): remise des runs AGENT par CAS, renvoi idempotent, attente indéfinie`.

### Task 7 : Résultats (FINI, DEMARRE, horloge)

**Files :**
- Create : `agent/ResultatsAgent.java`, `agent/DecalageHorloge.java`
- Modify : `scheduler/run/RunStateService.java` (`terminerAgent(Long runId, String lancementId, RunStatus statut, Integer code, String details, Instant finCorrigee) : boolean` — CAS `RUNNING → statut` conditionné à `lancement_id = :lancementId`, `ended_at = finCorrigee` ; `demarrageAgent(String lancementId, Instant debutCorrige, String pid)` — UPDATE ciblé `started_at`, `output_ref = "pid:" + pid` si `RUNNING`) ; `handleFailure` gagne une surcharge qui prend l'heure de fin.
- Test : `src/test/java/com/homelab/app/AgentResultatsTest.java`, `src/test/java/com/homelab/app/DecalageHorlogeTest.java`

**Interfaces :**
- Produces :
  - `DecalageHorloge.mesurer(Long agentId, Instant tsAgent, Instant tsServeur)`, `corriger(Long agentId, Instant tsAgent) : Instant` (moyenne glissante des 5 dernières mesures, en mémoire par agent ; sans mesure ⇒ `tsAgent`).
  - `ResultatsAgent.appliquer(Long agentId, Fini f)` : retrouve le run par `lancementId` ; inconnu ou run plus `RUNNING` ou autre `lancementId` ⇒ rien ; sinon : `code == 0 && motif == null` ⇒ `DONE_OK` ; `motif ∈ {null(code ≠ 0), DELAI}` ⇒ chemin `handleFailure` (relances `retryCount`) ; `motif ∈ {REFUSE, INTERROMPU}` ⇒ `DONE_KO` direct, détails préfixés du motif en français (« script refusé par l'agent : … », « interrompu par l'arrêt de l'agent ou de la machine ») ; `ARRETE` ⇒ rien (le run est déjà `ABORTED`). `finSortie` masquée par `ExecutorSupport.redact` avec les secrets du run. **Toujours** `Acquitte` renvoyé ensuite, même si rien n'a changé.
  - Appelé pour chaque `FINI` reçu et pour chaque élément de `Bonjour.resultats`.

- [ ] **Step 1 : tests rouges** — `finiOkPasseDoneOkEtAcquitte`, `finiRejoueUnSeulChangementDeuxAcquittements` (Review Focus 2), `finiDUnAncienLancementIgnoreMaisAcquitte`, `codeNonNulRelanceSelonRetryCount`, `delaiRelance`, `refuseEtInterrompuSansRelance` (retryCount=3 ⇒ `DONE_KO` direct, motif lisible dans `details`), `resultatsDuBonjourAppliquesEtChaineAvance` (étape suivante passe `PENDING`), `finSortieMasqueLesSecrets`, `heureDeFinCorrigeeDuDecalage` (agent en avance de 1 h ⇒ `endedAt` ≈ heure serveur) ; `DecalageHorlogeTest` (moyenne glissante, sans mesure).
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest='AgentResultatsTest,DecalageHorlogeTest'`).
- [ ] **Step 5 :** commit `feat(agents): application des résultats d'agent, relances par motif, heures corrigées`.

### Task 8 : Actions opérateur

**Files :**
- Modify : `scheduler/run/executors/AgentExecutor.java` (`abort`), `scheduler/OperatorService.java` (`rerunProduction`, `rerunRun` : 409 si un run `AGENT` concerné est `RUNNING`), `agent/RemiseDesRuns.java` (vidage de `agent_ordre_en_attente` à `BONJOUR`)
- Test : `src/test/java/com/homelab/app/AgentOperateurTest.java`

**Interfaces :**
- `AgentExecutor.abort(run)` : agent connecté ici ⇒ `Arreter{lancementId}` envoyé ; sinon ligne `agent_ordre_en_attente(type="ARRETER")` ; retourne `true` dans les deux cas (le run passe `ABORTED` par le chemin opérateur existant).
- Message 409 : « Relance impossible : un script tourne encore sur l'agent <nom> (run <id>), arrêtez d'abord le run ».
- `forceOk` et `resumeProduction` : inchangés (déjà refus de `RUNNING`) — un test le fige.

- [ ] **Step 1 : tests rouges** — `arreterAgentConnecteEnvoieArreter`, `arreterAgentHorsLigneMetEnFileEtEnvoieALaReconnexion` (file vidée après envoi), `finiArreteApresAbortSansEffet`, `relancerLaProductionRefusee409TantQuUnRunAgentTourne`, `relancerLeRunRefusee409`, `forcerOkRefuseSurRunAgentRunning`.
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest='AgentOperateurTest,ForceOkTest,ResumeProductionTest,OperatorRaceTest'`).
- [ ] **Step 5 :** commit `feat(agents): arrêt différé, relances refusées pendant l'exécution sur agent`.

### Task 9 : Temps réel et deux répliques

**Files :**
- Modify : `tempsreel/EvenementTempsReel.java` (`Type.AGENT_UPDATED`, fabrique `agent(Long agentId)` ; trame `{type, agentId, ts}`, ACL : visible des admins/opérateurs, sans filtre d'application), `tempsreel/RelaisOutbox.java` (`lire()` lit si `concentrateur.nombre() > 0 || agentRegistry.nombre() > 0` — via une interface `ClientsLocaux` pour éviter la dépendance circulaire), `agent/AgentRegistry.java` + `AgentService` (publient `AGENT_UPDATED` à connexion, déconnexion, suspension, version, modification), `agent/RemiseDesRuns.java` (écoute les `RUN_UPDATED` statut `PENDING` reçus localement **et** de l'outbox : run d'un job `AGENT` dont l'agent est connecté ici ⇒ `signaler`)
- Test : `src/test/java/com/homelab/app/AgentTempsReelTest.java`

- [ ] **Step 1 : tests rouges** — `connexionPublieAgentUpdated` (client temps réel de test reçoit `AGENT_UPDATED`), `runPendingVenuDeLOutboxReveilleLaRemise` (ligne `realtime_event` d'une autre origine ⇒ `LANCER` en < 1 s ; `scheduler.realtime.outbox-enabled=true` dans ce test), `outboxLueSansClientUIQuandUnAgentEstConnecte`.
- [ ] **Step 2–4 :** FAIL puis PASS (`mvn test -Dtest='AgentTempsReelTest,*TempsReel*'`).
- [ ] **Step 5 :** commit `feat(agents): événements AGENT_UPDATED, réveil de la remise entre répliques`.

### Task 10 : Supervision, alerte, exploitation

**Files :**
- Create : `agent/MetriquesAgents.java`, `agent/SurveillanceAgents.java`
- Modify : `scheduler/NotificationService.java` (`agentHorsLigne(String nom, long runsEnCours, long runsEnAttente, Instant depuis)` vers le webhook global), `k8s/ingress.yaml` (section `tls` avec le secret `app0000-tls` ; annotations `nginx.ingress.kubernetes.io/proxy-read-timeout: "3600"` et `proxy-send-timeout: "3600"`), `k8s/grafana-dashboard-app0000.yaml` (panneau stat « Agents par état » `sum by (etat) (scheduler_agents)` + timeseries `scheduler_agent_runs_en_cours`), `k8s/prometheus-rule.yaml` (`AgentHorsLigne` : `scheduler_agents{etat="HORS_LIGNE"} > 0` pendant 5 min), `docs/RUNBOOK-APP0000.md` (déclarer un agent, installer, régénérer un jeton, agent hors ligne avec runs en attente), `CLAUDE.md` (section agents)
- Test : `src/test/java/com/homelab/app/SurveillanceAgentsTest.java`

**Interfaces :**
- `MetriquesAgents` : MultiGauge `scheduler_agents{etat}` (toutes les valeurs de `EtatAgent`, zéros compris) et `scheduler_agent_runs_en_cours{agent}`, rafraîchis toutes les 5 s (même patron que `MetriquesParallelisme`).
- `SurveillanceAgents` (toutes les 30 s, sur la détentrice du lease) : agent hors ligne depuis ≥ 120 s avec runs `RUNNING` ou `PENDING` ⇒ une notification par épisode de coupure (mémorisée jusqu'au retour en ligne) + `AGENT_UPDATED`.
- Le secret TLS `app0000-tls` est créé à la main avec la CA mkcert (procédure dans le RUNBOOK), pas commité.

- [ ] **Step 1 : tests rouges** — `uneSeuleAlerteParCoupure`, `pasDAlerteSansRunEnAttente`, `metriquesParEtatAvecZeros`.
- [ ] **Step 2–4 :** FAIL puis PASS ; puis suite complète `mvn test` ⇒ tout vert.
- [ ] **Step 5 :** commit `feat(agents): métriques, alerte hors ligne, TLS et délais de l'ingress, runbook`.
- [ ] **Step 6 :** pousser la branche, ouvrir la PR Gitea (back d'abord ; ne pas fusionner).
