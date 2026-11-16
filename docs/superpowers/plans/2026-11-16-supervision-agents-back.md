# Supervision des agents, plan 1/3 : serveur (back)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** donner au serveur l'API qui permet à un administrateur de mettre à jour, désactiver, activer et désinstaller des agents, et au superviseur de machine d'interroger l'état souhaité, télécharger le paquet et rapporter son avancement.

**Architecture :** l'état souhaité (version cible, actif, désinstallation) est persisté sur la ligne `agent` ; le superviseur l'interroge en HTTP avec le jeton de l'agent (pull toutes les 30 s). Les paquets (jar) sont stockés en base dans une table séparée. Le serveur marque une mise à jour `REUSSIE` quand l'agent se reconnecte (`BONJOUR`) avec la version cible.

**Tech Stack :** Java 21, Spring Boot 3.4, Spring Data JPA, Flyway (H2 `MODE=PostgreSQL` et PostgreSQL), JUnit 5 + MockMvc.

**Spec :** `docs/superpowers/specs/2026-11-16-supervision-agents-design.md` (surtout §4.2 à §4.8 et §9). Plans suivants, écrits quand ce contrat est fusionné : agent (superviseur, installateurs), interface (page Agents).

## Global Constraints

- Package racine `com.homelab.app`, code, commentaires et messages **en français** ; migration `V30__supervision_agents.sql` (V29 est la dernière sur `main`), jamais de modification d'une ancienne migration ; SQL compatible H2 et PostgreSQL.
- Tout contrôleur est mappé sur deux préfixes : `/api/v1/...` et `/api/...`.
- Ordre de verrous : ligne `chain` → ligne `agent` (`AgentRepository.lockById`) → lignes `run`. Aucun envoi temps réel ni WebSocket dans une transaction : `tempsReel.publier(EvenementTempsReel.agent(id))` est déjà émis après commit.
- Jamais de jeton, de secret ni d'URL de webhook dans l'audit ni les journaux ; le jeton n'est jamais stocké en clair (empreinte SHA-256, `Jetons.empreinte`).
- Droits : mise à jour, désactiver, activer = `assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE)` ; désinstaller et dépôt de paquet = `assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE)`.
- Intervalle d'interrogation 30 s, délai de vérification 120 s (jusqu'à 10 min si le serveur était injoignable, côté superviseur), taille maximale d'un paquet 64 Mio, superviseur « absent » après plus de 2 minutes sans contact.
- Les tests tournent sur H2 ; `scheduler.enabled=false` ; commande : `mvn test -Dtest=<Classe>`.

## Review Focus

1. Deux administrateurs lancent en même temps « mise à jour » et « désactiver » sur le même agent : un seul passe, l'autre reçoit 409 (verrou de ligne agent).
2. « Désactiver » alors qu'un run est `RUNNING` sans « forcer » : 409, et la suspension posée au début est levée (l'agent n'est pas laissé suspendu).
3. Superviseur avec un jeton régénéré ou un agent supprimé : 401 sans corps, aucune information.
4. Dépôt d'un fichier qui n'est pas un jar, sans `Implementation-Version`, ou de plus de 64 Mio : 400 (413 pour la taille), rien d'écrit.
5. Même version déposée deux fois : identique (même empreinte) répond 200 sans doublon ; empreinte différente répond 409.
6. Rapport portant un `ordreId` périmé : 409, état inchangé. Ordre demandé pour un agent sans superviseur récent : 409.

---

## File Structure

- Create `src/main/resources/db/migration/V30__supervision_agents.sql` : colonnes sur `agent`, tables `agent_paquet` et `agent_paquet_contenu`.
- Create `agent/MajEtat.java`, `agent/EtapeSupervision.java` : énumérations.
- Create `domain/AgentPaquet.java`, `repository/AgentPaquetRepository.java`, `agent/PaquetAgentService.java`, `web/PaquetAgentController.java` : dépôt et lecture des paquets.
- Create `agent/SupervisionAgents.java` : demandes de l'administrateur (mise à jour, désactiver, activer, désinstaller, annuler) et règles du §9.
- Create `agent/SupervisionOrdre.java` : côté superviseur (état souhaité, rapports, transitions).
- Create `agent/AuthentificationSupervision.java` : filtre Bearer pour `/api/**/agents/supervision/**`.
- Create `web/SupervisionAdminController.java`, `web/SupervisionAgentController.java`.
- Modify `domain/Agent.java`, `repository/AgentRepository.java`, `web/AgentController.java` (`AgentView`), `agent/AgentRegistry.java` (passage à `REUSSIE` au `BONJOUR`), `config/SecurityConfig.java`, `application.properties` (taille multipart).
- Tests : `AgentSupervisionSchemaTest`, `AgentPaquetTest`, `AgentSupervisionAdminTest`, `AgentSupervisionOrdreTest`, `AgentSupervisionSecuriteTest`.

---

### Task 1 : Migration et modèle

**Files:** Create `V30__supervision_agents.sql`, `agent/MajEtat.java`, `agent/EtapeSupervision.java`, `domain/AgentPaquet.java`, `repository/AgentPaquetRepository.java` ; Modify `domain/Agent.java` ; Test `AgentSupervisionSchemaTest.java`.

**Interfaces:**
- Produces : `enum MajEtat { AUCUNE, DEMANDEE, TELECHARGEMENT, INSTALLATION, VERIFICATION, REUSSIE, ECHEC }` ; `enum EtapeSupervision { TELECHARGEMENT, INSTALLATION, VERIFICATION, ECHEC, SERVICE_ARRETE, SERVICE_DEMARRE, DESINSTALLATION }` ; sur `Agent` : `versionCible` (String, nul), `actifSouhaite` (boolean, vrai), `desinstallationDemandee` (boolean), `desinstalle` (boolean), `majEtat` (`MajEtat`, `AUCUNE`), `majMessage` (String), `majOrdreId` (long, 0), `majModifieLe` (Instant), `superviseurVersion` (String), `superviseurDernierContact` (Instant), avec accesseurs ; `AgentPaquet(id, version, sha256, taille, javaMinimum, creePar, creeLe)` sans le contenu ; `AgentPaquetRepository.findByVersion(String): Optional<AgentPaquet>` et `findAllByOrderByIdDesc()`.

- [ ] **Step 1 : test `AgentSupervisionSchemaTest`** : `agentCreeADesValeursParDefaut` (après `AgentService.creer`, `actifSouhaite` vrai, `majEtat` `AUCUNE`, `versionCible` nul, `desinstalle` faux) et `paquetEtContenuSeParent` (un `AgentPaquet` enregistré ne charge pas le contenu : la table `agent_paquet_contenu` a `paquet_id` clé primaire et clé étrangère `ON DELETE CASCADE`).
- [ ] **Step 2 :** `mvn test -Dtest=AgentSupervisionSchemaTest` : échec (colonnes absentes).
- [ ] **Step 3 :** migration (`BYTEA` pour `agent_paquet_contenu.contenu`, accepté par H2 en `MODE=PostgreSQL`), champs `Agent`, entité `AgentPaquet`, dépôt. Les colonnes existantes de `Agent` servent de modèle pour les annotations.
- [ ] **Step 4 :** tests de la classe et `mvn test -Dtest='Agent*Test'` : verts.
- [ ] **Step 5 :** commit `feat(supervision): modèle (migration V30, états, paquets)`.

### Task 2 : Paquets (dépôt, liste, lecture en flux)

**Files:** Create `agent/PaquetAgentService.java`, `web/PaquetAgentController.java` ; Modify `application.properties` (`spring.servlet.multipart.max-file-size=64MB`, `max-request-size=64MB`) ; Test `AgentPaquetTest.java`.

**Interfaces:**
- Consumes : Task 1.
- Produces : `record PaquetVue(String version, String sha256, long taille, int javaMinimum, String creePar, Instant creeLe)` ; `PaquetAgentService.deposer(byte[] jar, String who): PaquetVue` (lève `IllegalArgumentException` si ce n'est pas un jar, sans `Implementation-Version`, ou `Java-Minimum` illisible ; `ConflictException` si la version existe avec une autre empreinte ; idempotent si identique) ; `lister(): List<PaquetVue>` (plus récente d'abord, via `AgentService.comparerVersions`) ; `ecrire(String version, OutputStream sortie)` (écriture en flux côté Java depuis `agent_paquet_contenu` par `JdbcTemplate`, jamais toute l'entité ; le pilote PostgreSQL met le `bytea` entièrement en mémoire à la lecture, accepté pour une petite flotte) ; `plusRecente(): Optional<PaquetVue>`. Routes `POST /api/v1/agents/paquets` (multipart `fichier`) et `GET /api/v1/agents/paquets`, double mapping, `ADMINISTRATION:WRITE` pour déposer, `AGENT:READ` pour lister. Audit `UPLOAD_AGENT_PACKAGE` (version, empreinte, taille ; jamais le contenu).

- [ ] **Step 1 : tests** `AgentPaquetTest` : `deposerLitLaVersionDuManifeste`, `memeVersionMemeEmpreinteIdempotent`, `memeVersionAutreEmpreinte409`, `fichierQuiNEstPasUnJar400`, `sansVersionDansLeManifeste400`, `plusDe64Mio413`, `listeTrieePlusRecenteDAbord` (1.10.0 avant 1.9.0), `sansDroitAdministration403`, `auditSansContenu`. Les jars de test sont construits en mémoire avec `JarOutputStream` + `Manifest`.
- [ ] **Step 2 :** `mvn test -Dtest=AgentPaquetTest` : échec.
- [ ] **Step 3 :** implémentation (`java.util.jar.JarInputStream` pour le manifeste ; `MessageDigest` SHA-256 ; `Java-Minimum` facultatif, défaut 21).
- [ ] **Step 4 :** tests verts.
- [ ] **Step 5 :** commit `feat(supervision): dépôt et lecture des paquets d'agent`.

### Task 3 : Demandes de l'administrateur

**Files:** Create `agent/SupervisionAgents.java`, `web/SupervisionAdminController.java` ; Modify `repository/AgentRepository.java` (UPDATE ciblés), `repository/RunRepository.java` (`compterRemisNonTermines(agentId)`) ; Test `AgentSupervisionAdminTest.java`.

**Interfaces:**
- Consumes : Tasks 1-2, `AgentService.verrouiller` (rendre `protected`/package si besoin), `PaquetAgentService`.
- Produces : `SupervisionAgents.demanderMiseAJour(Long agentId, String version, String who): Agent`, `annulerMiseAJour(Long, String)`, `desactiver(Long, boolean forcer, String)`, `activer(Long, String)`, `desinstaller(Long, boolean forcer, String)` ; `boolean superviseurPresent(Agent a)` (contact < 2 min). Routes (double mapping) : `POST /agents/{id}/mise-a-jour` `{version}` ; `POST /agents/{id}/mise-a-jour/annuler` ; `POST /agents/mise-a-jour` `{ids:[…], version}` rendant `[{id, ok, motif}]` ; `POST /agents/{id}/desactiver` `{forcer}` ; `POST /agents/{id}/activer` ; `POST /agents/{id}/desinstaller` `{forcer}`. Audit : `UPDATE_AGENT_VERSION`, `DISABLE_AGENT`, `ENABLE_AGENT`, `UNINSTALL_AGENT` ; chaque changement incrémente `majOrdreId`.
- Règles (§9) : toute demande verrouille la ligne agent ; superviseur absent : 409 ; mise à jour en cours (`DEMANDEE`..`VERIFICATION`) : désactiver et désinstaller refusés (409), une nouvelle mise à jour remplace seulement une demande en `DEMANDEE` ; version inconnue : 404 ; désactiver/désinstaller : poser d'abord `suspendu`, vérifier les runs remis non terminés, et si présents sans `forcer` lever la suspension puis 409 ; `activer` annule `desinstallationDemandee` tant que l'étape `DESINSTALLATION` n'a pas été rapportée, et rétablit `actifSouhaite`.

- [ ] **Step 1 : tests** `AgentSupervisionAdminTest` : `miseAJourPoseLaVersionCible`, `miseAJourRefuseeSansSuperviseurRecent`, `miseAJourVersionInconnue404`, `nouvelleDemandeRemplaceUneDemandeNonCommencee`, `desactiverPendantUneMiseAJour409`, `desactiverAvecRunActifSansForcer409EtSuspensionLevee`, `desactiverForcerPoseActifSouhaiteFaux`, `activerRetabliEtAnnuleUneDesinstallation`, `desinstallerExigeAdministration403`, `selectionMultipleSauteLesAgentsAbsents`, `auditSansJeton`.
- [ ] **Step 2 :** échec.
- [ ] **Step 3 :** implémentation, avec UPDATE ciblés et `tempsReel.publier(...)` après commit comme `changerSuspension`.
- [ ] **Step 4 :** tests verts.
- [ ] **Step 5 :** commit `feat(supervision): demandes de mise à jour, désactivation et désinstallation`.

### Task 4 : API du superviseur (ordre, paquet, rapport)

**Files:** Create `agent/AuthentificationSupervision.java`, `agent/SupervisionOrdre.java`, `web/SupervisionAgentController.java` ; Modify `config/SecurityConfig.java`, `agent/AgentRegistry.java` ; Test `AgentSupervisionOrdreTest.java`, `AgentSupervisionSecuriteTest.java`.

**Interfaces:**
- Consumes : Tasks 1-3, `Jetons.empreinte`, `AgentRepository.findByJetonEmpreinte`.
- Produces (contrat exact, double mapping, préfixe `/agents/supervision`) :
  - `GET /ordre?version=<versionDuSuperviseur>` → `200 {"ordreId":7,"etat":"DEMANDEE","versionCible":"1.3.0"|null,"paquet":{"version":"1.3.0","sha256":"<hex>","taille":123456,"javaMinimum":21}|null,"actif":true,"desinstaller":false,"supprimerDonnees":false,"agentEnLigne":true,"versionAgentEnLigne":"1.2.1"|null}` ; enregistre `superviseurDernierContact` et `superviseurVersion`.
  - Règle de lecture de `etat` : le superviseur n'agit sur une nouvelle mise à jour que si `etat = DEMANDEE`, ou s'il reprend l'`ordreId` qu'il a journalisé ; `ECHEC`/`REUSSIE`/`AUCUNE` = rien à faire (`versionCible` reste renseignée après `ECHEC`/`REUSSIE` et ne déclenche pas d'exécution). Agent `desinstalle` : ordre inerte (`actif=false`, `desinstaller=false`, `versionCible`/`paquet` nuls, `etat=AUCUNE`) jusqu'à la régénération du jeton.
  - `GET /paquets/{version}` → `application/java-archive`, écrit en flux côté Java (le pilote PostgreSQL met toutefois le `bytea` entièrement en mémoire à la lecture : N téléchargements = N x la taille du jar, accepté pour une petite flotte), en-tête `X-Sha256`.
  - `POST /rapport` `{"ordreId":7,"etape":"<EtapeSupervision>","message":"…","versionInstallee":"1.2.1","serviceActif":true}` → `204` ; `409` si `ordreId` périmé.
  - `SupervisionOrdre.etat(Agent, String versionSuperviseur): OrdreVue`, `rapporter(Long agentId, RapportSupervision r)` ; transitions : `TELECHARGEMENT`/`INSTALLATION`/`VERIFICATION` font avancer `majEtat` ; `ECHEC` pose `majEtat=ECHEC` et `majMessage` ; `DESINSTALLATION` pose `desinstalle=true` ; `SERVICE_ARRETE`/`SERVICE_DEMARRE` mettent à jour l'état du service affiché.
  - `AuthentificationSupervision` : filtre `OncePerRequestFilter` sur ces routes, `Authorization: Bearer <jeton>`, agent retrouvé par empreinte ; 401 sans corps sinon ; l'identifiant de l'agent est posé en attribut de requête.
  - `AgentRegistry` : sur `BONJOUR` accepté, si `version == versionCible` et `majEtat ∈ {INSTALLATION, VERIFICATION}`, passer à `REUSSIE` (UPDATE ciblé, événement temps réel).
  - `SecurityConfig` : `permitAll` pour ces routes (même mécanisme que `AgentWebSocketConfig.CHEMINS`), CSRF déjà désactivé.

- [ ] **Step 1 : tests** `AgentSupervisionOrdreTest` : `ordreRenvoieLEtatSouhaite`, `ordreEnregistreLeContactEtLaVersion`, `paquetTelechargeAvecSonEmpreinte`, `rapportFaitAvancerLEtat`, `rapportOrdreIdPerime409`, `bonjourALaVersionCiblePasseReussie`, `bonjourAUneAutreVersionNeChangePasLEtat`, `echecConserveLeMotif` ; `AgentSupervisionSecuriteTest` : `sansJeton401`, `jetonRegenere401SansCorps`, `agentSupprime401`, `unAgentNeLitPasLOrdreDUnAutre` (l'ordre renvoyé est toujours celui de l'agent du jeton).
- [ ] **Step 2 :** échec.
- [ ] **Step 3 :** implémentation ; `GET /paquets/{version}` en `StreamingResponseBody`.
- [ ] **Step 4 :** tests verts, puis `mvn test -Dtest='Agent*Test'`.
- [ ] **Step 5 :** commit `feat(supervision): API du superviseur (ordre, paquet, rapport)`.

### Task 5 : Vues, documentation, suite complète

**Files:** Modify `web/AgentController.java` (`AgentView` : ajouter `superviseurPresent`, `superviseurVersion`, `majEtat`, `majMessage`, `versionCible`, `actifSouhaite`, `desinstalle`, `versionDisponible`), `CLAUDE.md`, `docs/RUNBOOK-APP0000.md` ; Test `AgentApiTest` (compléter) + `AgentSupervisionAdminTest`.

**Interfaces:** Consumes : Tasks 1-4. Produces : champs ci-dessus dans `GET /agents` et `GET /agents/{id}` (l'interface les lit) ; `versionDisponible` = `PaquetAgentService.plusRecente()` quand elle dépasse la version de l'agent (`comparerVersions`), sinon nul.

- [ ] **Step 1 : tests** : `vueExposeLEtatDeMiseAJour`, `versionDisponibleSeulementSiPlusRecente`, `projectionPourJobWriteNExposePasLaSupervision` (la projection `AgentChoix` reste inchangée).
- [ ] **Step 2 :** échec ; **Step 3 :** implémentation et documentation (CLAUDE.md : section « Supervision des agents » avec les règles de verrous et le contrat ; runbook : dépôt d'un paquet, mise à jour, panne).
- [ ] **Step 4 :** `mvn test` complet, 0 échec attendu.
- [ ] **Step 5 :** commit `feat(supervision): vues et documentation`, pousser la branche, ouvrir la PR.

## Self-review

- Couverture du spec : §4.2 (Task 4), §4.3 (Task 1), §4.4 (Tasks 3-4), §4.5 et §4.6 (Task 3), §4.8 (Tasks 2-3), §9 (Tasks 2-4) ; §4.1, §4.6 côté machine, §4.7 et §4.9 relèvent des plans agent et interface.
- Le contrat de la Task 4 est la référence des deux autres plans : tout changement passe par une mise à jour de ce fichier.
