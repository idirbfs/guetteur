# Instance unique d'agent (connexions concurrentes) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deux installations de l'agent qui partagent un même jeton ne se délogent plus l'une l'autre : le serveur refuse la connexion d'une instance différente tant qu'une session vivante existe, l'agent patiente, la page Agents signale le conflit, le paquet .deb arrête l'ancienne unité système.

**Architecture:** Chaque installation tire un UUID (`instance`) conservé dans son répertoire de données et l'envoie dans BONJOUR. Le serveur décide dans **un seul UPDATE conditionnel** de `agent` (atomique entre répliques, sans verrou applicatif) : même instance, absence d'instance ou session non vivante = la nouvelle session gagne (comme aujourd'hui) ; instance différente face à une session vivante = fermeture 4409, trace en base et audit. Le contrat (section suivante) est figé : back, agent et front se font en parallèle.

**Tech Stack:** back Spring Boot 3.4 / Java 21 / Flyway (H2 + PostgreSQL) ; agent Java 21 sans framework (`java.net.http.WebSocket`) ; front Angular ; `postinst` POSIX sh.

**Spec:** décision de l'utilisateur du 2026-11-17 (énoncé reproduit dans « Contrat » et « Global Constraints »). Pas de spec séparée. Contexte : `CLAUDE.md` du back, javadoc de `AgentRegistry` (« La dernière connexion gagne », l. 41-49).

## Contrat (fixe, source de vérité pour les trois dépôts)

**1. BONJOUR, champ facultatif `instance`** (agent vers serveur)
- JSON : `"instance": "<uuid>"`, chaîne. Écrit par l'agent seulement s'il en a un ; omis sinon (format historique inchangé).
- Forme valide côté serveur : `^[A-Za-z0-9-]{1,36}$` (UUID canonique en pratique). Absent, vide, d'un autre type ou ne respectant pas la forme : traité comme **absent** (jamais une erreur : un champ facultatif ne doit pas invalider le BONJOUR, cf. `texteTolerantOuNull`).
- `protocole` reste `1` : changement compatible dans les deux sens (un ancien serveur ignore le champ, un ancien agent ne l'envoie pas).

**2. Refus d'une connexion concurrente** (serveur vers agent)
- Fermeture WebSocket avec le code **`4409`** (plage privée 4000-4999 ; 4401 est déjà pris par le temps réel UI, 4500 par `SESSION_NOT_RELIABLE`). Aucun message `REFUS` n'est envoyé avant : le code suffit.
- Motif (reason) : `agent déjà connecté depuis <hôte> (instance <8 premiers caractères>)`. `<hôte>` = `agent.hote` de la session vivante (« hôte inconnu » si null), tronqué ; motif tronqué à **123 octets UTF-8** (limite RFC 6455 : un motif plus long fait échouer la fermeture).
- L'agent détecte le refus **au code 4409 seulement** (le motif est destiné aux journaux et à l'humain).

**3. Vue agent** (`GET /api/v1/agents`, `/agents/{id}`, champ `agent` du détail ; `AgentController.AgentView`), trois champs ajoutés **en fin** de record :
- `connexionConcurrenteRefuseeLe` : instant ISO-8601 ou `null` (dernier refus).
- `connexionConcurrenteRefuseeHote` : chaîne ou `null` (hôte annoncé dans le BONJOUR refusé).
- `connexionConcurrenteRecente` : booléen, vrai si le dernier refus date de moins de 900 s (3 nouvelles tentatives à 5 min). L'interface n'affiche le bandeau que si `true`.

**4. Colonnes `agent`** (migration **`V32__agent_instance_unique.sql`**, 1er numéro libre : V31 est la dernière dans toutes les worktrees ; revérifier `ls src/main/resources/db/migration` au moment d'écrire) : `session_instance VARCHAR(36)`, `connexion_refusee_le TIMESTAMP`, `connexion_refusee_hote VARCHAR(255)`, toutes NULL par défaut.

**5. « Session vivante »** (définition unique) : ligne `agent` avec `replique_connectee IS NOT NULL` **et** `session_id IS NOT NULL` **et** `dernier_contact >= maintenant - scheduler.agents.hors-ligne-secondes` (30 s, valeur existante). Raisons : (a) c'est exactement le seuil à partir duquel l'interface affiche l'agent hors ligne, donc « l'agent paraît hors ligne = on peut le remplacer » ; (b) le battement fait 10 s : 30 s tolère trois battements manqués ; (c) le balayage `silence-max-secondes` (45 s) ferme les sessions muettes plus tard : il ne doit pas bloquer une vraie reconnexion pendant 15 s de plus. Une fermeture propre met `replique_connectee = NULL` (`fermerSession`) : session non vivante immédiatement.

**6. Règle de décision au BONJOUR** (dans l'UPDATE, jamais en lecture puis écriture) : la session est ouverte si l'une des conditions est vraie : BONJOUR sans instance valide ; `session_instance` en base nulle (session précédente sans instance) ; `session_instance` = instance annoncée ; session non vivante (point 5). Sinon : refus 4409. Sans aucun effet sur la ligne (ni version, ni hôte, ni dernier contact) : c'est ce qui arrête l'alternance des informations dans l'interface.

**7. Délai de l'agent** : après un 4409, nouvelle tentative après `Delais.refusMs()` (300 000 ms, valeur existante), sans backoff exponentiel.

## Global Constraints

- Documentation, commentaires, journaux et messages en français (CLAUDE.md).
- Back : toute évolution de modèle = nouvelle migration Flyway, jamais de modification d'une ancienne ; SQL compatible H2 `MODE=PostgreSQL` **et** PostgreSQL. Jamais de `:param is null` sur un paramètre String dans un JPQL (PostgreSQL : « could not determine data type of parameter », que H2 ne reproduit pas) : comparer à une valeur calculée en Java.
- Back : **pas de Mockito** dans les nouveaux tests (vrai serveur, `FauxAgent`, `JdbcTemplate`, sondages bornés, aucune attente fixe). Mise à jour d'état par UPDATE ciblé ; jamais de jeton ni d'empreinte dans un journal ou l'audit.
- Back : tout nouveau contrôleur garde le double mapping ; ici aucun nouveau contrôleur.
- Agent : Java 21, aucune dépendance ajoutée ; le jeton n'est jamais journalisé.
- Front : `npx ng test --watch=false` et `npx ng build` verts ; le libellé n'est jamais porté par la seule couleur.
- Commandes. Back : `export JAVA_HOME=~/.jdks/openjdk-27.0.1.0.3` puis `MVN=/home/idir/git/APP0000-wt-e0/.superpowers/tools/apache-maven-3.9.11/bin/mvn` ; `$MVN -q test -DargLine="-Dnet.bytebuddy.experimental=true"` (une classe : ajouter `-Dtest=Classe`). Agent : `mvn -q test` (même JAVA_HOME si besoin). Front : `npx ng test --watch=false`, `npx ng build`.
- Commits terminés par `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Fin de branche : push + PR Gitea, jamais de merge local (mémoire utilisateur).

## Review Focus

1. Deux BONJOUR de deux instances **simultanés** sur deux répliques : un seul doit gagner (garanti par l'UPDATE conditionnel ; test B3 sur le SQL, pas de verrou applicatif).
2. Ancien agent 1.x (sans `instance`) face à un nouvel agent : « dernière connexion gagne » conservé ; la cohabitation ne cesse donc qu'après arrêt de l'ancienne unité (tâche A4) : à dire explicitement à l'exploitation.
3. Session morte non détectée (kill -9, coupure réseau) : le remplaçant d'une autre instance est accepté dès que `dernier_contact` dépasse 30 s ; le refus de la veille ne bloque pas.
4. Instance invalide ou énorme dans BONJOUR (nombre, tableau, 10 000 caractères, caractères de contrôle) : traitée comme absente, BONJOUR accepté, rien de brut écrit en base ni journalisé.
5. Redémarrage de la même installation (même UUID) pendant que son ancienne session n'est pas encore tombée : jamais refusée. Si l'UUID ne peut pas être persisté (répertoire en lecture seule), l'agent n'envoie **aucune** instance (il ne doit pas en inventer une nouvelle à chaque démarrage, ce qui provoquerait des auto-refus).

## Parallélisme

```
Contrat (ci-dessus, figé)
  ├─ BACK    : B1 -> B2 -> B3 -> B4         (B1 et B2 indépendants, B3 dépend des deux, B4 de B1)
  ├─ AGENT   : A1 -> A2 -> A3 ; A4 (postinst) indépendant de A1-A3
  └─ FRONT   : F1 -> F2
```
Les trois dépôts avancent en parallèle (un sous-agent par dépôt). Intégration finale : lancer le back (`mvn spring-boot:run` sur H2/Postgres de dev) et deux agents locaux de même jeton avec deux répertoires de journal différents (section « Vérification bout en bout »).

## Carte des fichiers

Back (`/home/idir/git/APP0000-wt-instance`, branche `feat/agent-instance-unique`) :
- Créer `src/main/resources/db/migration/V32__agent_instance_unique.sql`
- Créer `src/main/java/com/homelab/app/agent/ConnexionConcurrente.java` (décision de motif, marquage, audit, throttle d'audit)
- Modifier `domain/Agent.java`, `repository/AgentRepository.java`, `agent/protocole/MessageAgent.java`, `agent/protocole/CodecMessages.java`, `agent/AgentRegistry.java`, `web/AgentController.java`, `docs/RUNBOOK-APP0000.md`, `CLAUDE.md` (une ligne), `test/.../FauxAgent.java`
- Créer les tests `AgentInstanceSchemaTest`, `CodecMessagesInstanceTest`, `AgentInstanceUniqueTest`, `AgentVueConnexionConcurrenteTest` (tous dans `src/test/java/com/homelab/app/`)

Agent (`/home/idir/git/APP0000-AGENT-wt-instance`) :
- Créer `src/main/java/com/homelab/agent/IdentifiantInstance.java`
- Modifier `Messages.java`, `Coordinateur.java`, `Agent.java`, `ClientServeur.java`, `packaging/linux/postinst`
- Créer `packaging/linux/tests/postinst-ancienne-unite.sh`
- Tests : `IdentifiantInstanceTest`, ajouts à `MessagesTest`, `CoordinateurTest`, `ClientServeurTest`

Front (`/home/idir/git/APP0000-UI-wt-instance`) :
- Créer `src/app/pages/agent-connexion-concurrente.ts` et `.spec.ts`
- Modifier `src/app/models.ts`, `src/app/pages/agent-test-util.ts`, `src/app/pages/agents.ts`, `src/app/pages/agents.spec.ts`

Superviseur : **non concerné**. Il parle en HTTP (`ClientOrdre`, routes `/agents/supervision/**`, `AuthentificationSupervision`), sans session WebSocket ni BONJOUR : rien ne peut être refusé par le code 4409. Limite connue : deux superviseurs partageant le jeton remontent chacun leur état (`superviseurVersion`) ; hors périmètre (voir Risques).

---

# BACK

### Task B1: Schéma, entité et requêtes

**Files:**
- Create: `src/main/resources/db/migration/V32__agent_instance_unique.sql`
- Modify: `src/main/java/com/homelab/app/domain/Agent.java`, `src/main/java/com/homelab/app/repository/AgentRepository.java`
- Test: `src/test/java/com/homelab/app/AgentInstanceSchemaTest.java`

**Interfaces:**
- Produces (`Agent`) : `String getSessionInstance()`, `Instant getConnexionRefuseeLe()`, `String getConnexionRefuseeHote()` (+ setters, colonnes `session_instance`, `connexion_refusee_le`, `connexion_refusee_hote`).
- Produces (`AgentRepository`) :
  - `int ouvrirSession(Long id, String empreinte, String version, int protocole, String hote, String os, String java, String replique, String sessionId, Instant maintenant, String capacites, String instance, String instanceComparee, boolean sansInstance, Instant seuilVivante)` : remplace l'ancienne signature (un seul appelant, `AgentRegistry.inscrire`). `instance` (nullable) est écrite dans `session_instance` ; `instanceComparee` vaut `instance` si non nul, sinon la chaîne `"\u0000sans"` (jamais égale à une vraie valeur : évite `:p is null`) ; `sansInstance` est déduit côté Java et passé en `boolean sansInstance`. Clause `where` : `a.id = :id and a.jetonEmpreinte = :empreinte and (:sansInstance = true or a.sessionInstance is null or a.sessionInstance = :instanceComparee or a.repliqueConnectee is null or a.sessionId is null or a.dernierContact is null or a.dernierContact < :seuilVivante)`.
  - `int marquerConnexionRefusee(Long id, String empreinte, Instant maintenant, String hote)` : UPDATE ciblé de `connexion_refusee_le` et `connexion_refusee_hote`.
- `fermerSession` (existante) met en plus `session_instance = NULL` quand elle libère la session (même condition `session_id`).

- [ ] **Step 1: Écrire le test `AgentInstanceSchemaTest`** (`@SpringBootTest`, `JdbcTemplate`) :
  - `lesTroisColonnesExistentEtSontNullParDefaut` : `AgentService.creer(...)`, lire la ligne : `session_instance`, `connexion_refusee_le`, `connexion_refusee_hote` sont tous `null`.
  - `ouvrirSessionRefuseUneInstanceDifferenteFaceAUneSessionVivante` : `agents.ouvrirSession(..., instance "A", ..., seuil = now-30s)` rend 1 ; un second appel avec instance `"B"` et le même seuil rend **0** et laisse `version`, `hote`, `session_id` intacts ; avec instance `"A"` rend 1 ; avec instance `null` rend 1 ; après `update agent set dernier_contact = now-120s`, instance `"B"` rend 1.
  - `marquerConnexionRefuseeNeToucheQueSesColonnes` : `version` et `session_id` inchangés, `connexion_refusee_hote` écrit ; jeton d'empreinte différente : 0 ligne.
- [ ] **Step 2: Lancer** `$MVN -q test -DargLine="-Dnet.bytebuddy.experimental=true" -Dtest=AgentInstanceSchemaTest`. Attendu : échec de compilation / colonnes absentes.
- [ ] **Step 3: Migration V32** : trois `ALTER TABLE agent ADD COLUMN ...` (une instruction par colonne, syntaxe commune H2/PostgreSQL, comme `V31`), commentaire d'en-tête en français.
- [ ] **Step 4: Entité et dépôt** : champs + accesseurs dans `Agent` (`@Column(name=...)`), nouvelle signature d'`ouvrirSession` et `marquerConnexionRefusee` (`@Transactional @Modifying`, mêmes annotations que `ouvrirSession`) ; compléter la javadoc d'`ouvrirSession` (« la dernière connexion gagne SAUF instance différente face à une session vivante »). Adapter l'unique appelant dans `AgentRegistry.inscrire` en passant `instance = null`, `sansInstance = true` provisoirement (la vraie logique arrive en B3) pour que la suite compile et passe.
- [ ] **Step 5: Lancer** le test de la classe, puis `AgentSchemaTest` et `AgentConnexionTest` (non-régression). Attendu : PASS.
- [ ] **Step 6: Commit**
```bash
git add src/main/resources/db/migration/V32__agent_instance_unique.sql src/main/java/com/homelab/app/domain/Agent.java src/main/java/com/homelab/app/repository/AgentRepository.java src/main/java/com/homelab/app/agent/AgentRegistry.java src/test/java/com/homelab/app/AgentInstanceSchemaTest.java
git commit -m "feat: colonnes et requêtes de l'instance de session d'agent (V32)"
```

### Task B2: Champ `instance` du BONJOUR (protocole serveur)

**Files:**
- Modify: `src/main/java/com/homelab/app/agent/protocole/MessageAgent.java`, `src/main/java/com/homelab/app/agent/protocole/CodecMessages.java`, `src/test/java/com/homelab/app/FauxAgent.java`
- Test: `src/test/java/com/homelab/app/CodecMessagesInstanceTest.java`

**Interfaces:**
- Produces : `MessageAgent.Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts, List<String> enCours, List<Fini> resultats, List<String> capacites, String instance)` (canonique) ; les deux constructeurs existants (9 et 10 arguments) sont conservés et délèguent avec `instance = null`. Accesseur `instance()` rend `null` ou une valeur déjà **validée** (`^[A-Za-z0-9-]{1,36}$`) : le constructeur canonique ramène à `null` tout le reste.
- Produces (`FauxAgent`) : `static MessageAgent.Bonjour bonjour(String nom, String version, String instance)` ; `MessageAgent.Bienvenue direBonjour(String nom, String version, String instance)` ; `CloseStatus fermeture()` existe déjà.

- [ ] **Step 1: Écrire `CodecMessagesInstanceTest`** (JUnit pur, sans Spring) :
  - `bonjourSansInstanceNeLEcritPas` : `CodecMessages.ecrire(bonjour sans instance)` ne contient pas `"instance"`.
  - `bonjourAvecInstanceAllerRetour` : `lire(ecrire(b)).instance()` = `"3f2b8c1e-0000-4000-8000-000000000001"`.
  - `instanceInvalideDevientAbsente` : paramétré sur `"instance":42`, `"instance":["a"]`, `"instance":""`, `"instance":"a b"`, 10 000 caractères, `"x\u0000y"` : le BONJOUR est lu (nom, version intacts) et `instance()` est `null`.
- [ ] **Step 2: Lancer** `-Dtest=CodecMessagesInstanceTest`. Attendu : FAIL (méthode absente).
- [ ] **Step 3: Implémenter** : composant `instance` dans le record, validation par `Pattern` statique dans le constructeur canonique ; `CodecMessages.noeud` écrit `instance` seulement si non nul ; `decoder` lit `c.texteTolerantOuNull("instance")` ; compléter la javadoc de `CodecMessages` (liste des champs facultatifs) et de `Bonjour`.
- [ ] **Step 4: Ajouter les helpers de `FauxAgent`** (signatures ci-dessus), sans modifier les existants.
- [ ] **Step 5: Lancer** `-Dtest=CodecMessagesInstanceTest+CodecMessagesTest`. Attendu : PASS.
- [ ] **Step 6: Commit**
```bash
git add src/main/java/com/homelab/app/agent/protocole src/test/java/com/homelab/app/FauxAgent.java src/test/java/com/homelab/app/CodecMessagesInstanceTest.java
git commit -m "feat: champ facultatif instance dans le BONJOUR"
```

### Task B3: Refus d'une connexion concurrente

**Files:**
- Create: `src/main/java/com/homelab/app/agent/ConnexionConcurrente.java`
- Modify: `src/main/java/com/homelab/app/agent/AgentRegistry.java` (méthode `inscrire`, constructeur, javadoc l. 41-49 réécrite), `src/main/java/com/homelab/app/agent/SessionAgent.java` (aucune modification attendue ; `fermer(CloseStatus)` existe)
- Test: `src/test/java/com/homelab/app/AgentInstanceUniqueTest.java`

**Interfaces:**
- Consumes : B1 (`ouvrirSession` à 15 paramètres, `marquerConnexionRefusee`, `Agent.getSessionInstance()`), B2 (`Bonjour.instance()`, `FauxAgent.direBonjour(nom, version, instance)`).
- Produces (`ConnexionConcurrente`, `@Component`, `@ConditionalOnProperty` comme `AgentRegistry`) :
  - `static final int CODE = 4409;`
  - `CloseStatus refuser(Agent existant, String empreinte, Bonjour b)` : lit l'agent à jour, écrit `marquerConnexionRefusee`, audite, publie l'événement temps réel (`PublicateurTempsReel.publier(EvenementTempsReel.agent(id))`), rend `new CloseStatus(CODE, motif)`.
  - `static String motif(String hoteVivant, String instanceVivante)` : `agent déjà connecté depuis <hôte> (instance <8 car.>)`, ≤ 123 octets UTF-8 (hôte tronqué en conséquence, jamais au milieu d'un caractère).
  - Audit : `audit.record("AGENT_CONNEXION_CONCURRENTE_REFUSEE", "agent " + nom, "systeme", details)` avec `details` = `connexion concurrente refusée depuis <hôte refusé> (instance <8 car.>) : agent déjà connecté depuis <hôte vivant> (instance <8 car.>)` ; **jamais** de jeton ni d'empreinte. Limitation du flot : pas d'audit si `connexion_refusee_le` de l'agent a moins de 60 s (le marquage en base, lui, est toujours écrit).
- Dans `AgentRegistry.inscrire`, sous les mêmes verrous qu'aujourd'hui : appeler `ouvrirSession` avec `instance = b.instance()`, `sansInstance = (b.instance() == null)`, `seuilVivante = horloge.now().minusSeconds(proprietes.getHorsLigneSecondes())`. Si `lignes == 0` : relire l'agent ; absent ou empreinte différente = comportement actuel (« agent supprimé ou jeton régénéré », 1008) ; sinon = conflit : `s.fermer(connexionConcurrente.refuser(...))` et `return false` (la session n'est ni accueillie ni inscrite dans `parAgent`, aucun BIENVENUE, aucune mise à jour de version/hôte, pas de `reussirMiseAJour`).

- [ ] **Step 1: Écrire `AgentInstanceUniqueTest`** (mêmes conventions que `AgentConnexionTest` : `@SpringBootTest(RANDOM_PORT)`, `declarer()`, `sonder()`, `JdbcTemplate`) :
  - `memeInstanceLaNouvelleSessionRemplaceLAncienne` : deux `FauxAgent`, instance `I1` ; le second reçoit BIENVENUE, le premier est fermé 1008 « connexion remplacée… » (comportement actuel).
  - `instanceDifferenteEstRefuseeAvecLeCode4409` : le second `FauxAgent` (instance `I2`) est fermé : `fermeture().getCode() == 4409` et `getReason()` commence par `agent déjà connecté depuis hote-` ; le premier reste ouvert, `agent.version`, `agent.hote` et `session_id` en base inchangés ; **aucun** BIENVENUE reçu par le second (`recus()` sans `Bienvenue`).
  - `sansInstanceLaDerniereConnexionGagne` (agent ancien) : trois cas : A sans instance puis B sans instance ; A avec `I1` puis B sans instance ; A sans instance puis B avec `I2` : B gagne chaque fois.
  - `unBonjourNeBloquePasUneSessionNonVivante` : A (`I1`) connecté, puis `jdbc.update("update agent set dernier_contact = ? where id = ?", now-31 s)` ; B (`I2`) est accueilli. Variante limite : `now-5 s` : refusé.
  - `sessionFermeeProprementLibereLInstance` : A se ferme (`close`), `sonder` hors ligne ; B (`I2`) est accueilli immédiatement.
  - `sessionVivanteSurUneAutreRepliqueRefuse` : `jdbc.update` pose `replique_connectee='autre-replique', session_id='autre-session', session_instance='I1', dernier_contact=now, hote='proxmox-1'` sans session locale ; un `FauxAgent` `I2` est refusé 4409, motif contenant `proxmox-1` ; avec `I1` il est accueilli ; avec `dernier_contact = now-120 s` et `I2` il est accueilli.
  - `leRefusEstMarqueEtAudite` : après un refus, `connexion_refusee_le` non nul (≈ maintenant), `connexion_refusee_hote = "hote-<nom>"` (l'hôte du BONJOUR refusé) ; une ligne `audit_log` d'action `AGENT_CONNEXION_CONCURRENTE_REFUSEE`, cible `agent <nom>`, dont `details` ne contient ni le jeton en clair ni son empreinte (assertions `doesNotContain(d.jeton())` et `doesNotContain(empreinte)`). Un deuxième refus dans les 60 s ne crée **pas** de deuxième ligne d'audit mais met à jour `connexion_refusee_le`.
  - `deuxBonjourSimultanesDInstancesDifferentesUnSeulGagne` : deux fils démarrés par un `CountDownLatch`, deux `FauxAgent` (`I1`, `I2`) qui disent BONJOUR ensemble sur un agent sans session : exactement un reçoit BIENVENUE, l'autre est fermé 4409 ; `session_instance` en base = celle du gagnant. Répéter 20 fois (agents neufs à chaque tour).
  - `uneInstanceInvalideEstTraiteeCommeAbsente` : BONJOUR brut (`envoyerBrut`) avec `"instance":42` : BIENVENUE reçu, `session_instance` null.
  - `leMotifTientEn123OctetsMemeAvecUnHoteLong` : test unitaire de `ConnexionConcurrente.motif("é".repeat(300), "x".repeat(36))` : `getBytes(UTF_8).length <= 123`, pas de caractère coupé (le résultat se relit sans U+FFFD).
  - `lAgentRefuseEstAnnonceAuxEcrans` : après un refus, `registre`/`PublicateurTempsReel` a publié un `AGENT_UPDATED` (sonder la file `realtime_event` comme `AgentTempsReelTest`).
- [ ] **Step 2: Lancer** `-Dtest=AgentInstanceUniqueTest`. Attendu : FAIL (pas de refus, code 1008 ou remplacement).
- [ ] **Step 3: Implémenter `ConnexionConcurrente`** (signatures ci-dessus) et câbler `AgentRegistry` (nouveau paramètre de constructeur `ConnexionConcurrente`; ajuster les éventuels appelants de test via Spring, aucun `new AgentRegistry(` dans les tests). Réécrire la javadoc de classe : règle de décision (contrat §5 et §6), seuil, comportement entre répliques (aucun lease requis : la poignée de main est acceptée sur n'importe quelle réplique, la décision est dans l'UPDATE). Journal : `log.warn("Agent {} : connexion concurrente refusée (hôte {}, instance {})", ...)` sans jeton.
- [ ] **Step 4: Lancer** `-Dtest=AgentInstanceUniqueTest`, puis tout le paquet agent : `$MVN -q test -DargLine="-Dnet.bytebuddy.experimental=true" -Dtest='Agent*Test,Codec*Test,EtatAgentTest'`. Attendu : PASS (notamment `AgentConnexionTest#secondeConnexionRemplaceLaPremiere`, `connexionRemplaceeSurUneAutreRepliqueFermeeAuBattement`).
- [ ] **Step 5: Commit**
```bash
git add src/main/java/com/homelab/app/agent src/test/java/com/homelab/app/AgentInstanceUniqueTest.java
git commit -m "feat: connexion concurrente d'une autre instance d'agent refusée (4409)"
```

### Task B4: Vue agent et documentation

**Files:**
- Modify: `src/main/java/com/homelab/app/web/AgentController.java` (record `AgentView` et `vue(Agent, ...)`), `docs/RUNBOOK-APP0000.md` (section agents, l. ~312), `CLAUDE.md` (une ligne dans « Exploitation » : instance unique, code 4409)
- Test: `src/test/java/com/homelab/app/AgentVueConnexionConcurrenteTest.java`

**Interfaces:**
- Consumes : B1 (`Agent.getConnexionRefuseeLe()/Hote()`).
- Produces : `AgentView(..., boolean agentCapableMajSuperviseur, Instant connexionConcurrenteRefuseeLe, String connexionConcurrenteRefuseeHote, boolean connexionConcurrenteRecente)` : calcul de `recente` par `ClockService.now()` (injecter le service dans le contrôleur) : `le != null && le >= now - 900 s` ; constante `static final int REFUS_RECENT_SECONDES = 900`. Tous les chemins qui construisent la vue (liste, détail, création, régénération) passent par `vue(...)` : un seul point à modifier.

- [ ] **Step 1: Écrire `AgentVueConnexionConcurrenteTest`** :
  - `uneVueSansRefusRendNullNullFalse`.
  - `uneVueApresRefusExposeLeHoteEtLaDate` : `jdbc.update` pose `connexion_refusee_le = now-60 s`, `connexion_refusee_hote = 'ancien-pve'` ; `GET /api/v1/agents/{id}` : champs `connexionConcurrenteRefuseeHote = "ancien-pve"`, `...RefuseeLe` non nul, `...Recente = true`.
  - `unRefusDeMoinsDeQuinzeMinutesEstRecentAuDeLaPasIlNeLEstPlus` : `now-14 min` vrai, `now-16 min` faux (dates toujours exposées).
  - `lAncienneVueNeCasseRien` : les champs historiques (`version`, `hote`, `agentCapableMajSuperviseur`) restent présents (assertion sur quelques clés).
- [ ] **Step 2: Lancer** `-Dtest=AgentVueConnexionConcurrenteTest`. Attendu : FAIL.
- [ ] **Step 3: Implémenter** l'ajout en fin de record, le calcul, la documentation (RUNBOOK : symptôme « connexion concurrente refusée », cause, action : arrêter l'ancienne unité `sudo systemctl disable --now app0000-agent.service`, vérifier la page Agents ; rappeler que le superviseur n'est pas concerné ; ligne CLAUDE.md).
- [ ] **Step 4: Lancer la suite complète** : `$MVN -q test -DargLine="-Dnet.bytebuddy.experimental=true"`. Attendu : PASS.
- [ ] **Step 5: Commit**
```bash
git add src/main/java/com/homelab/app/web/AgentController.java src/test/java/com/homelab/app/AgentVueConnexionConcurrenteTest.java docs/RUNBOOK-APP0000.md CLAUDE.md
git commit -m "feat: la vue agent expose la dernière connexion concurrente refusée"
```

---

# AGENT

### Task A1: Champ `instance` du BONJOUR (agent)

**Files:**
- Modify: `src/main/java/com/homelab/agent/Messages.java` (record `Bonjour`, `noeud`, `lire`)
- Test: `src/test/java/com/homelab/agent/MessagesTest.java`

**Interfaces:**
- Produces : `Bonjour(String nom, String version, int protocole, String java, String os, String hote, Instant ts, List<String> enCours, List<Fini> resultats, List<String> capacites, String instance)` ; les constructeurs à 9 et 10 arguments restent (instance `null`). `instance()` nul ou chaîne.

- [ ] **Step 1: Tests** dans `MessagesTest` : `bonjourSansInstanceNeLEcritPas` (le JSON ne contient pas `"instance"`), `bonjourAvecInstanceAllerRetour` (`"3f2b8c1e-0000-4000-8000-000000000001"`), `bonjourSansChampInstanceSeLitAvecInstanceNulle`.
- [ ] **Step 2: Lancer** `mvn -q test -Dtest=MessagesTest`. Attendu : FAIL.
- [ ] **Step 3: Implémenter** (même modèle que `capacites` : écrit seulement si non nul ; lu avec `texteOuNull(racine, "instance")`).
- [ ] **Step 4: Lancer** `mvn -q test -Dtest=MessagesTest`. Attendu : PASS.
- [ ] **Step 5: Commit**
```bash
git add src/main/java/com/homelab/agent/Messages.java src/test/java/com/homelab/agent/MessagesTest.java
git commit -m "feat: champ instance dans le BONJOUR"
```

### Task A2: Identifiant d'instance persistant et envoi

**Files:**
- Create: `src/main/java/com/homelab/agent/IdentifiantInstance.java`
- Modify: `src/main/java/com/homelab/agent/Coordinateur.java` (`bonjour()`, nouveau setter), `src/main/java/com/homelab/agent/Agent.java` (`lancerAgent`)
- Test: `src/test/java/com/homelab/agent/IdentifiantInstanceTest.java`, ajout à `CoordinateurTest`

**Interfaces:**
- Consumes : A1 (`Bonjour` à 11 composants).
- Produces :
  - `final class IdentifiantInstance { static final String FICHIER = "instance-id"; static Optional<String> chargerOuCreer(Path repertoire); }` : fichier `<repertoireJournal>/instance-id` (répertoire de données de l'agent : le journal, déjà privé 700, créé par `Journal.ouvrir`, `/var/lib/app0000-agent` par défaut sous Linux, `%ProgramData%\App0000Agent\journal` sous Windows). Contenu : l'UUID (`UUID.randomUUID()`) + `\n`. Lecture : accepte seulement un UUID valide (`UUID.fromString` + forme canonique) ; contenu absent, vide, corrompu ou illisible : régénéré et réécrit. Écriture : fichier temporaire créé avec droits `rw-------` (`PosixFilePermissions`, atomique à la création), puis `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` ; sous Windows (pas de vue POSIX) création simple, l'ACL héritée du répertoire privé suffit (l'identifiant n'est pas un secret). Toute `IOException` à l'écriture : journalise un avertissement explicite (« identifiant d'instance non persisté : aucune instance annoncée, la dernière connexion gagnera ») et rend `Optional.empty()` : **jamais** un UUID éphémère (Review Focus 5).
  - `Coordinateur.definirInstance(String instance)` (nullable, `volatile`), utilisé par `bonjour()` pour renseigner le dernier composant.
- Dans `Agent.lancerAgent`, après `Journal.ouvrir` : `coordinateur.definirInstance(IdentifiantInstance.chargerOuCreer(c.repertoireJournal()).orElse(null))` et un `INFO` « instance <8 premiers car.> » (jamais le jeton).

- [ ] **Step 1: Tests** `IdentifiantInstanceTest` (`@TempDir`) : `creeLUuidAuPremierDemarrage` (fichier présent, UUID valide) ; `lesDemarragesSuivantsRelisentLeMemeUuid` ; `uneValeurCorrompueEstRegeneree` (contenu `n'importe quoi`, puis fichier vide) ; `lesDroitsSontEn600` (`assumeTrue` POSIX ; `rw-------`) ; `repertoireEnLectureSeuleRendVideSansUuidEphemere` (`assumeTrue` POSIX et non root ; `chmod 500` ; résultat `Optional.empty()` et aucun fichier créé) ; `deuxRepertoiresDonnentDeuxUuidDifferents`. Test `CoordinateurTest#bonjourPorteLInstanceDefinie` et `#bonjourSansInstanceDefinieLaisseLeChampNul`.
- [ ] **Step 2: Lancer** `mvn -q test -Dtest='IdentifiantInstanceTest,CoordinateurTest'`. Attendu : FAIL.
- [ ] **Step 3: Implémenter** selon les signatures et la règle d'écriture ci-dessus.
- [ ] **Step 4: Lancer** les deux classes puis `mvn -q test`. Attendu : PASS.
- [ ] **Step 5: Commit**
```bash
git add src/main/java/com/homelab/agent src/test/java/com/homelab/agent
git commit -m "feat: identifiant d'instance persistant envoyé dans le BONJOUR"
```

### Task A3: Refus 4409, journal explicite et délai long

**Files:**
- Modify: `src/main/java/com/homelab/agent/ClientServeur.java` (`Session`, `onClose`, `boucle`)
- Test: `src/test/java/com/homelab/agent/ClientServeurTest.java`

**Interfaces:**
- Consumes : contrat §2 et §7.
- Produces : `static final int CODE_CONNEXION_CONCURRENTE = 4409` (dans `ClientServeur`) ; `Session` gagne `volatile int codeFermeture` et `volatile String raisonFermeture` renseignés par `onClose`, et un drapeau `concurrente` vrai si le code vaut 4409. Dans `boucle`, `concurrente` choisit `pause = delais.refusMs()` (comme `refusee`) et journalise **au niveau WARNING**, en français, une ligne du type : `connexion refusée par le serveur : <raison>. Une autre installation de cet agent est déjà connectée avec ce jeton (service système app0000-agent.service resté actif ?). Nouvelle tentative dans 300 s.` (la raison est celle du serveur, tronquée à 200 car. ; jamais le jeton).

- [ ] **Step 1: Test** dans `ClientServeurTest` (`FauxServeur` existant : sur BONJOUR il appelle `c.close(4409, "agent déjà connecté depuis pve-1 (instance 3f2b8c1e)")`) : `codeDeRefusConcurrentEspaceLesTentatives` : `Delais(200, 45_000, 50, 100, 60_000)` ; après la 1re connexion et 1,5 s, `connexions.get() == 1` (pas de boucle rapide) ; `bonjourPorteLInstanceDuCoordinateur` : `coordinateur.definirInstance("abc")`, le BONJOUR reçu par le faux serveur a `instance == "abc"` ; `uneFermetureNormaleReconnecteVite` (code 1000, `Delais` rapides : au moins 2 connexions en 2 s) ; `uneFermeture1008NeDeclenchePasLeDelaiLong` (même vérification). Pour le journal : brancher un `Handler` `java.util.logging` de test sur `Logger.getLogger(ClientServeur.class.getName())` et vérifier un message WARNING contenant `déjà connectée` ou le texte du motif et `300` ; ne contient pas `jeton-secret`.
- [ ] **Step 2: Lancer** `mvn -q test -Dtest=ClientServeurTest`. Attendu : FAIL (reconnexion rapide).
- [ ] **Step 3: Implémenter** dans `onClose` et `boucle` ; ne pas modifier le chemin `Refus` existant (protocole).
- [ ] **Step 4: Lancer** `mvn -q test`. Attendu : PASS.
- [ ] **Step 5: Commit**
```bash
git add src/main/java/com/homelab/agent/ClientServeur.java src/test/java/com/homelab/agent/ClientServeurTest.java
git commit -m "feat: connexion concurrente refusée (4409), nouvelle tentative après 5 minutes"
```

### Task A4: postinst, arrêt de l'ancienne unité système

**Files:**
- Modify: `packaging/linux/postinst`
- Create: `packaging/linux/tests/postinst-ancienne-unite.sh`
- Test: ce script (POSIX sh, exécuté hors root grâce à `APP0000_ROOT`)

**Interfaces:**
- Produces (fonction de `postinst`) : `arreter_ancienne_unite()`, appelée **juste après** le `case "$1"` (avant la création de l'utilisateur et la vérification systemd : elle doit agir même sans linger). Règles :
  - Détection : `OLD=app0000-agent.service` ; fichiers candidats `$R/etc/systemd/system/$OLD` et `$R/lib/systemd/system/$OLD` ; **jamais** `/usr/lib/systemd/user` (unité utilisateur de ce paquet) ; plus, hors test, `systemctl is-active --quiet "$OLD"` / `is-enabled` au niveau système (une unité dont le fichier a déjà été retiré par dpkg peut tourner encore). Un lien symbolique `…/multi-user.target.wants/$OLD` compte comme « activée ».
  - Si rien : aucun message, aucun effet.
  - Sinon : annonce claire sur stdout (« Ancienne unité système app0000-agent.service détectée : elle se connecterait avec le même jeton que le service utilisateur de app0000 et les deux se délogeraient. Arrêt et désactivation. »), `systemctl stop "$OLD"` puis `systemctl disable "$OLD"` (erreurs tolérées avec `|| true` : l'installation ne doit jamais échouer pour cela), message de succès ou d'avertissement (« toujours actif »).
  - Suppression : **aucune**. Pour chaque fichier détecté, `dpkg -S "$f"` : propriétaire = un paquet (autre que ce paquet ou ce paquet) : annoncer « fichier fourni par le paquet X, conservé » ; aucun propriétaire : annoncer « fichier non géré par un paquet, conservé : le supprimer à la main après vérification ». La configuration `/etc/app0000-agent/agent.properties` n'est pas touchée (déjà conservée, `chmod 640` existant).
  - `$R` vide en root : jamais de préfixe (même garde que les autres scripts). Ne jamais utiliser `rm`.
  - Substituts de test : commandes `systemctl`/`dpkg` résolues par `PATH` ; le script de test place des substituts exécutables dans un répertoire temporaire en tête de `PATH` qui enregistrent leurs arguments dans un fichier.

- [ ] **Step 1: Écrire `packaging/linux/tests/postinst-ancienne-unite.sh`** : crée un `APP0000_ROOT` temporaire, substituts `systemctl`/`dpkg`/`id` (id renvoyant un utilisateur non root pour honorer `APP0000_ROOT`), et vérifie par `grep` sur la sortie et le journal des appels : `sansAncienneUniteRienNEstFait` (aucun appel `stop`/`disable`) ; `uniteDansEtcSystemdArreteeEtDesactivee` (appels `stop app0000-agent.service` puis `disable app0000-agent.service`, fichier toujours présent) ; `uniteDansLibSystemdIdem` ; `uniteUtilisateurDansUsrLibIgnoree` (fichier seulement sous `usr/lib/systemd/user` : aucun appel) ; `fichierSansPaquetConserveEtAnnonce` (`dpkg -S` échoue : message « non géré par un paquet ») ; `fichierDUnPaquetConserveEtAnnonce` ; `ancienneConfigurationConservee` (`etc/app0000-agent/agent.properties` présent avant et après, contenu identique) ; `unEchecDeSystemctlNeFaitPasEchouerPostinst` (substitut `systemctl` qui sort 1 : code de sortie 0 du `postinst`). Chaque cas affiche `OK`/`ECHEC` et le script sort non nul au premier échec. Pour isoler la fonction sans exécuter tout `postinst` (useradd, loginctl), l'extraire par `sed -n '/^arreter_ancienne_unite()/,/^}/p'` et la sourcer dans le test ; l'appel dans `postinst` reste une seule ligne.
- [ ] **Step 2: Lancer** `sh packaging/linux/tests/postinst-ancienne-unite.sh`. Attendu : ECHEC (fonction absente).
- [ ] **Step 3: Implémenter** la fonction et son appel dans `postinst` ; `sh -n packaging/linux/postinst` doit passer.
- [ ] **Step 4: Lancer** `sh -n packaging/linux/postinst && sh packaging/linux/tests/postinst-ancienne-unite.sh`. Attendu : tous `OK`. Si `shellcheck` est installé, l'exécuter sur `postinst` (non bloquant s'il est absent). Puis `bash packaging/linux/construire-deb.sh` si l'outillage local le permet (dpkg-deb présent) pour vérifier que le paquet se construit.
- [ ] **Step 5: Commit**
```bash
git add packaging/linux/postinst packaging/linux/tests/postinst-ancienne-unite.sh
git commit -m "feat(deb): arrêt et désactivation de l'ancienne unité système app0000-agent.service"
```

---

# FRONT

### Task F1: Modèle et libellé

**Files:**
- Modify: `src/app/models.ts` (interface `Agent`), `src/app/pages/agent-test-util.ts` (fabrique `AGENT` : trois valeurs par défaut `null`, `null`, `false`)
- Create: `src/app/pages/agent-connexion-concurrente.ts`, `src/app/pages/agent-connexion-concurrente.spec.ts`

**Interfaces:**
- Consumes : contrat §3.
- Produces : `Agent.connexionConcurrenteRefuseeLe: string | null`, `Agent.connexionConcurrenteRefuseeHote: string | null`, `Agent.connexionConcurrenteRecente: boolean` ; `export function texteConnexionConcurrente(a: Agent): string | null` : `null` si `!a.connexionConcurrenteRecente` ou date absente/invalide ; sinon `Connexion concurrente refusée depuis <hôte> le <date>` avec `<hôte>` = `connexionConcurrenteRefuseeHote ?? 'hôte inconnu'` et `<date>` = `Intl.DateTimeFormat('fr-FR', { dateStyle: 'short', timeStyle: 'short' })` (fuseau du navigateur ; tests en `timeZone` explicite via un second paramètre optionnel `fuseau?: string`).

- [ ] **Step 1: Spec** : `texteConnexionConcurrente` rend `null` sans refus ; `null` si `Recente` faux même avec une date ; `Connexion concurrente refusée depuis pve-1 le 17/11/2026 09:30` pour `{ Le: '2026-11-17T08:30:00Z', Hote: 'pve-1', Recente: true }` avec `fuseau = 'Europe/Paris'` ; `hôte inconnu` sans hôte ; `null` pour une date illisible.
- [ ] **Step 2: Lancer** `npx ng test --watch=false`. Attendu : FAIL (module absent).
- [ ] **Step 3: Implémenter** modèle, fabrique de test et fonction pure.
- [ ] **Step 4: Lancer** `npx ng test --watch=false`. Attendu : PASS.
- [ ] **Step 5: Commit**
```bash
git add src/app/models.ts src/app/pages/agent-test-util.ts src/app/pages/agent-connexion-concurrente.ts src/app/pages/agent-connexion-concurrente.spec.ts
git commit -m "feat: modèle et libellé de la connexion concurrente refusée"
```

### Task F2: Affichage sur la page Agents

**Files:**
- Modify: `src/app/pages/agents.ts` (colonne état/hôte, ligne 152, et en-tête du détail, ligne 217), `src/app/pages/agents.spec.ts`

**Interfaces:**
- Consumes : F1 (`texteConnexionConcurrente`), `Agent.connexionConcurrenteRecente`.
- Produces : dans la cellule hôte de chaque ligne, un bloc `<span class="sous alerte" data-connexion-concurrente role="status">` contenant le texte (jamais seulement une couleur : icône « ⚠ » en plus du texte) quand `texteConnexionConcurrente(a)` est non nul ; le même texte dans le détail (`d.agent`). Méthode du composant `concurrente(a: Agent): string | null` qui délègue à la fonction pure.

- [ ] **Step 1: Tests** dans `agents.spec.ts` (rendu du composant avec la fabrique `AGENT`) : `affichePourLAgentConcerneSeulement` (deux agents, un seul porte `[data-connexion-concurrente]`, texte `Connexion concurrente refusée depuis pve-1 le …`) ; `nAffichePasUnRefusAncien` (`Recente: false`) ; `leDetailRepeteLAvertissement`.
- [ ] **Step 2: Lancer** `npx ng test --watch=false`. Attendu : FAIL.
- [ ] **Step 3: Implémenter** le gabarit et la méthode ; style `.alerte` cohérent avec `.attente` existant (variables de thème de la page).
- [ ] **Step 4: Lancer** `npx ng test --watch=false && npx ng build`. Attendu : PASS et build sans erreur ni avertissement nouveau.
- [ ] **Step 5: Commit**
```bash
git add src/app/pages/agents.ts src/app/pages/agents.spec.ts
git commit -m "feat: page Agents, avertissement de connexion concurrente refusée"
```

---

## Vérification bout en bout (après les trois branches)

1. Démarrer le back sur la branche (Postgres de dev : valide aussi la requête `ouvrirSession` sous PostgreSQL, que H2 ne couvre pas).
2. Créer un agent, lancer deux agents locaux avec le même jeton et deux fichiers `agent.properties` à `journal.repertoire` distincts : le premier est en ligne, le second journalise le refus 4409 puis attend 5 min ; la page Agents affiche « Connexion concurrente refusée depuis <hôte> le <date> » et la version ne bascule plus.
3. Arrêter le premier : le second est accepté à sa prochaine tentative (≤ 5 min) ; `kill -9` du premier : accepté après 30 s de silence.
4. Installer le .deb sur une machine avec `app0000-agent.service` système actif : unité arrêtée et désactivée, message affiché, fichier conservé.
5. Ordre de déploiement : back d'abord (ignore l'absence d'`instance`), puis agents/paquet, puis front. Retour arrière du back sans retirer V32 : les colonnes ajoutées sont ignorées par l'ancien code.

## Self-review

- Couverture : contrat (champ, code, motif, vue), session vivante et répliques, audit sans jeton, migration, compat sans instance, UUID persistant 600 Linux/Windows, 4409 + délai long, superviseur vérifié (HTTP, non concerné), postinst, front : chacun a une tâche et des tests nommés.
- Cohérence des noms : `ouvrirSession` à 15 paramètres (B1) appelée par B3 ; `Bonjour.instance()` / `texteTolerantOuNull` (B2) ; `ConnexionConcurrente.CODE`/`motif` (B3) ; champs de vue identiques dans B4, F1 et le contrat §3 ; `CODE_CONNEXION_CONCURRENTE = 4409` (A3) = contrat §2.
- Proportion : les corps de code sont laissés aux implémenteurs ; seuls signatures, valeurs fixées, tests et commandes sont donnés.

## Risques

- **Cohabitation avec un agent 1.x tant qu'il tourne** : un agent sans `instance` remplace toujours (règle de rétrocompatibilité voulue). Le refus ne protège donc le nouvel agent que contre un autre agent ≥ cette version ; c'est le `postinst` (A4) qui arrête l'ancienne unité. Option non retenue, à trancher si besoin : refuser un BONJOUR sans instance face à une session vivante avec instance (casserait la reconnexion d'un agent légitime rétrogradé).
- **Un agent qui ne persiste pas son UUID** (répertoire en lecture seule) n'annonce rien : retour à « dernière connexion gagne » pour lui, avec un avertissement dans son journal.
- **Deux installations partageant le même répertoire de données** partageraient l'UUID et ne seraient pas distinguées ; déjà non supportées (journal commun). Cas réel à vérifier : ancienne installation root et nouvelle installation app0000 utilisent toutes deux `/var/lib/app0000-agent` par défaut ; l'ancienne ne lit pas le fichier, donc pas de souci tant qu'elle est sans instance, mais un fichier `instance-id` créé par root serait illisible par `app0000` (permissions 600) : A2 régénère alors (écriture impossible aussi : voir le comportement « repertoire en lecture seule », aucune instance annoncée). À contrôler sur la machine Proxmox (propriétaire de `/var/lib/app0000-agent`, déjà corrigé par `install -d -o app0000` du postinst).
- **Décalage d'horloge entre répliques** : `dernier_contact` est écrit avec l'horloge de la réplique propriétaire, comparé à celle de la réplique qui reçoit le BONJOUR ; un décalage de quelques secondes déplace d'autant le seuil de 30 s. Acceptable (NTP) ; pas de correction.
- **Fenêtre de 5 min** : une vraie bascule vers une autre instance, juste après une panne de moins de 30 s de la première, peut attendre jusqu'à 5 min (une tentative). Délai réglable via `Delais.refusMs()` si l'exploitation le juge long.
- **Motif de fermeture** plafonné à 123 octets (RFC 6455) : un motif trop long ferait échouer la fermeture ; couvert par un test.
- **Flot d'audit** : limité à une ligne par agent et par minute ; le marquage en base est écrit à chaque refus.
- **PostgreSQL non couvert par les tests** (H2 seulement) : requête conditionnelle sans `:param is null` pour cette raison ; la vérification bout en bout (étape 1) la valide en conditions réelles.
- **Superviseur** : non refusé (HTTP) ; deux superviseurs sur le même jeton continueront d'alterner `superviseurVersion`. Hors périmètre ; à traiter séparément si le cas se présente.
- **Numéro de migration** : V32 est libre aujourd'hui dans toutes les worktrees ; un autre chantier peut la prendre avant le merge (renuméroter alors, jamais modifier une migration appliquée).
