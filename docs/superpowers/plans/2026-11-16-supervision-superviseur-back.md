# Supervision des agents, plan 1b : serveur, mise à jour du superviseur par l'agent

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** ajouter au serveur la seconde cible de mise à jour, `SUPERVISEUR`, pilotée par l'administrateur et exécutée par l'agent via sa connexion WebSocket.

**Architecture :** mêmes règles et mêmes états que la cible `AGENT` (plan 1), avec ses propres colonnes ; un ordre `MAJ_SUPERVISEUR` envoyé sur la session de l'agent après commit ; les rapports de l'agent arrivent par un message `RAPPORT_MAJ_SUPERVISEUR` ; la réussite est constatée par l'interrogation du superviseur.

**Tech Stack :** Java 21, Spring Boot 3.4, JPA, Flyway (H2 `MODE=PostgreSQL` et PostgreSQL), WebSocket, JUnit 5.

**Spec :** `docs/superpowers/specs/2026-11-16-supervision-agents-design.md` §10 (addendum) puis §4 et §9. **Base :** la branche `feat/supervision-agents-back` (PR #60 non fusionnée) : le code du plan 1 y est.

## Global Constraints

- Mêmes contraintes que le plan 1 (`2026-11-16-supervision-agents-back.md`) : français, double mapping `/api/v1` et `/api`, ordre de verrous chaîne → agent → run, aucun envoi temps réel ni WebSocket dans une transaction (envoi après commit), `UPDATE` ciblés, jamais de jeton dans l'audit, SQL compatible H2 et PostgreSQL, nouvelle migration `V31__supervision_superviseur.sql` (V30 est celle du plan 1), jamais de modification d'une migration publiée.
- Les messages WebSocket sont additifs : protocole inchangé (valeur `scheduler.agents.protocole` non modifiée). Un champ inconnu est ignoré, un type inconnu est rejeté : n'envoyer `MAJ_SUPERVISEUR` qu'aux agents ayant annoncé la capacité `MAJ_SUPERVISEUR`.
- Messages (exacts) : serveur vers agent `{"type":"MAJ_SUPERVISEUR","ordreId":12,"version":"1.4.0","sha256":"<hex>","taille":123456,"javaMinimum":21}` ; agent vers serveur `{"type":"RAPPORT_MAJ_SUPERVISEUR","ordreId":12,"etape":"TELECHARGEMENT|INSTALLATION|VERIFICATION|ECHEC","message":"…","versionInstallee":"1.3.0"}` ; `BONJOUR` : champ facultatif `"capacites":["MAJ_SUPERVISEUR"]`.
- Même délai d'abandon qu'au plan 1 : 15 minutes sans nouvelle, ou agent hors ligne.

## Review Focus

1. Ancien agent sans capacité : demande refusée (409), aucun message envoyé ; un ancien `BONJOUR` sans `capacites` reste accepté.
2. Agent déconnecté pendant la mise à jour : à la reconnexion, l'ordre en cours est renvoyé une seule fois ; un rapport d'un `ordreId` périmé reçoit un rejet sans changer l'état.
3. Les deux cibles en même temps sur la même machine : les états, les numéros d'ordre et les verrous restent indépendants (une demande sur l'une ne bloque pas l'autre, sauf règle explicite).
4. `REUSSIE` seulement quand le superviseur annonce la version cible ; un `ECHEC` du même ordre l'emporte ensuite.
5. Un rapport `RAPPORT_MAJ_SUPERVISEUR` d'un agent pour une autre machine ou sans ordre en cours est ignoré (jamais de changement d'état pour un autre agent).

---

## File Structure

- Create `V31__supervision_superviseur.sql` ; modify `domain/Agent.java`, `repository/AgentRepository.java`.
- Modify `agent/protocole/MessageAgent.java`, `agent/protocole/CodecMessages.java` (+ `CodecMessagesTest`), `agent/AgentWebSocketHandler.java`, `agent/AgentRegistry.java`.
- Create `agent/SupervisionSuperviseur.java` (demandes de l'administrateur pour la cible `SUPERVISEUR`), routes dans `web/SupervisionAdminController.java`.
- Modify `agent/SupervisionOrdre.java` (réussite sur interrogation ; route du paquet), `web/AgentController.java` (`AgentView`), `CLAUDE.md`, `docs/RUNBOOK-APP0000.md`.
- Tests : `AgentSuperviseurModeleTest`, `AgentProtocoleSuperviseurTest`, `AgentSuperviseurAdminTest`, `AgentSuperviseurRapportTest`.

### Task 1 : Modèle et capacités

**Files:** Create `V31__supervision_superviseur.sql` ; Modify `domain/Agent.java`, `repository/AgentRepository.java` ; Test `AgentSuperviseurModeleTest.java`.

**Interfaces:** Produces, sur `Agent` : `superviseurVersionCible` (String), `superviseurMajEtat` (`MajEtat`, défaut `AUCUNE`), `superviseurMajMessage` (String), `superviseurMajOrdreId` (long, 0), `superviseurMajModifieLe` (Instant), `capacites` (String, liste séparée par des virgules, nul) avec accesseurs et `boolean aCapacite(String)`.

- [ ] **Step 1 :** test `valeursParDefaut` (nouvel agent : `AUCUNE`, ordre 0, aucune capacité) et `aCapaciteLitLaListe`.
- [ ] **Step 2 :** `mvn test -Dtest=AgentSuperviseurModeleTest` : échec. **Step 3 :** migration (une instruction `ALTER` par colonne, valeurs par défaut), champs. **Step 4 :** vert, puis `Agent*Test`. **Step 5 :** commit `feat(supervision): modèle de la cible superviseur`.

### Task 2 : Protocole (BONJOUR, MAJ_SUPERVISEUR, RAPPORT_MAJ_SUPERVISEUR)

**Files:** Modify `MessageAgent.java`, `CodecMessages.java`, `AgentWebSocketHandler.java` ; Test `CodecMessagesTest` (compléter), `AgentProtocoleSuperviseurTest.java`.

**Interfaces:** Produces `MessageAgent.MajSuperviseur(long ordreId, String version, String sha256, long taille, int javaMinimum)` et `MessageAgent.RapportMajSuperviseur(long ordreId, EtapeMaj etape, String message, String versionInstallee)` (`EtapeMaj { TELECHARGEMENT, INSTALLATION, VERIFICATION, ECHEC }`) ; `Bonjour` gagne `List<String> capacites` (absent ou nul = vide, ancien constructeur conservé) ; le codec lit et écrit les deux messages avec les champs exacts ci-dessus.

- [ ] **Step 1 : tests** : `bonjourSansCapacitesAccepte`, `bonjourAvecCapacites`, `majSuperviseurSerialiseExactement` (JSON de référence copié du plan), `rapportLuAvecChampsNuls`, `rapportEtapeInconnue` (rejet), `agentAncienNeRecoitJamaisMajSuperviseur` (l'envoi refuse si `aCapacite` est faux).
- [ ] **Step 2 :** échec. **Step 3 :** codec et gestion dans `AgentWebSocketHandler` (le rapport est confié au service de la Task 4 par l'extension `autreMessage` ; ici il est seulement décodé). Enregistrer `capacites` à l'ouverture de session (`ouvrirSession` étendu). **Step 4 :** vert. **Step 5 :** commit `feat(supervision): messages MAJ_SUPERVISEUR et capacités`.

### Task 3 : Demandes de l'administrateur (cible SUPERVISEUR)

**Files:** Create `agent/SupervisionSuperviseur.java` ; Modify `web/SupervisionAdminController.java`, `repository/AgentRepository.java`, `agent/AgentRegistry.java` (envoi après commit, renvoi au `BIENVENUE`) ; Test `AgentSuperviseurAdminTest.java`.

**Interfaces:** Consumes Tasks 1-2 et `SupervisionAgents` (règles de référence du plan 1). Produces `SupervisionSuperviseur.demanderMiseAJour(Long agentId, String version, String who): Agent`, `annuler(Long, String)`, `abandonner(Long, String)` ; routes (double mapping, `AGENT:WRITE`) `POST /agents/{id}/superviseur/mise-a-jour` `{version}`, `POST /agents/{id}/superviseur/mise-a-jour/annuler`, `POST /agents/{id}/superviseur/mise-a-jour/abandonner`, `POST /agents/superviseur/mise-a-jour` `{ids, version}` (réponse `[{id, ok, motif}]`) ; audit `UPDATE_SUPERVISOR_VERSION`.
- Règles : verrou de la ligne agent d'abord ; version inconnue 404 ; agent non connecté ou sans capacité 409 (messages distincts) ; mise à jour de la même cible en cours 409 ; chaque changement incrémente `superviseurMajOrdreId` ; demande remplaçable seulement en `DEMANDEE` ; annulation seulement en `DEMANDEE` ; abandon si agent hors ligne ou `superviseurMajModifieLe` de plus de 15 minutes, sinon 409 ; action sans effet : ni incrément ni audit ; l'ordre est envoyé sur la session de l'agent **après commit** et renvoyé une fois à la reconnexion (`BIENVENUE`) si l'état est `DEMANDEE`, `TELECHARGEMENT`, `INSTALLATION` ou `VERIFICATION`.

- [ ] **Step 1 : tests** : `demandePoseLaVersionEtEnvoieLOrdre`, `refuseUnAgentSansCapacite409`, `refuseUnAgentHorsLigne409`, `versionInconnue404`, `deuxiemeDemandeEnCours409`, `remplacementSeulementEnDemandee`, `annulerSeulementEnDemandee`, `abandonnerApresQuinzeMinutesOuHorsLigne`, `actionSansEffetNeChangeRien`, `lesDeuxCiblesSontIndependantes`, `ordreRenvoyeUneSeuleFoisALaReconnexion`, `selectionMultipleDonneUnMotifParAgent`, `auditSansJeton`.
- [ ] **Step 2 :** échec. **Step 3 :** implémentation. **Step 4 :** vert, `Agent*Test`. **Step 5 :** commit `feat(supervision): demandes de mise à jour du superviseur`.

### Task 4 : Rapports de l'agent et réussite

**Files:** Modify `agent/SupervisionOrdre.java`, `agent/AgentWebSocketHandler.java`, `repository/AgentRepository.java` ; Test `AgentSuperviseurRapportTest.java`.

**Interfaces:** Produces `SupervisionSuperviseur.rapporter(Long agentIdDeLaSession, MessageAgent.RapportMajSuperviseur r)` ; l'identité vient de la session authentifiée, jamais du message. Le route de paquet (`GET /agents/supervision/paquets/{version}`) sert la version si elle est la `versionCible` **ou** la `superviseurVersionCible` de l'agent du jeton, sinon 404.
- Transitions comme pour la cible agent : `TELECHARGEMENT` depuis `DEMANDEE|TELECHARGEMENT`, `INSTALLATION` depuis `DEMANDEE..INSTALLATION`, `VERIFICATION` depuis `DEMANDEE..VERIFICATION`, `ECHEC` depuis `DEMANDEE..REUSSIE` ; `VERIFICATION` reçue en `REUSSIE` acceptée sans changement ; `ordreId` périmé ignoré (journal à niveau debug, aucun changement) ; garde par `UPDATE` conditionnel sur `superviseurMajOrdreId`.
- Réussite : dans l'interrogation du superviseur (`interroger`), si `version` annoncée `== superviseurVersionCible` et état `INSTALLATION|VERIFICATION`, passer à `REUSSIE` (UPDATE ciblé, événement temps réel après commit).

- [ ] **Step 1 : tests** : `rapportFaitAvancerLEtat`, `ordrePerimeIgnore`, `echecApresReussiAccepte`, `reussiteQuandLeSuperviseurAnnonceLaVersionCible`, `autreVersionNeChangeRien`, `unAgentNeRapportePasPourUnAutre`, `paquetServiPourLesDeuxCibles`, `paquetRefuseHorsCibles404`.
- [ ] **Step 2 :** échec. **Step 3 :** implémentation. **Step 4 :** vert. **Step 5 :** commit `feat(supervision): rapports de mise à jour du superviseur`.

### Task 5 : Vues, documentation, suite complète

**Files:** Modify `web/AgentController.java` (`AgentView` : `superviseurVersionCible`, `superviseurMajEtat`, `superviseurMajMessage`, `superviseurVersionDisponible` (comme `versionDisponible`), `agentCapableMajSuperviseur`), `CLAUDE.md` (messages et règles de la cible `SUPERVISEUR`), `docs/RUNBOOK-APP0000.md` ; Test `AgentApiTest` (compléter).

- [ ] **Step 1 : tests** : `vueExposeLEtatDuSuperviseur`, `projectionAgentChoixInchangee`. **Step 2 :** échec. **Step 3 :** implémentation et documentation (messages, capacités, règles d'abandon, trajet de l'ordre). **Step 4 :** `mvn test` complet, 0 échec. **Step 5 :** commit `feat(supervision): vues et documentation de la cible superviseur`.

## Self-review

- §10 du spec : cibles indépendantes (T1, T3), trajet par la WebSocket de l'agent et capacités (T2, T3), réussite par l'interrogation (T4), règles reprises (T3, T4), droits et audit (T3), vues (T5).
- Les plans de l'agent (superviseur et agent, paquets `.deb` et `.exe`) et de l'interface consomment les messages exacts ci-dessus.
