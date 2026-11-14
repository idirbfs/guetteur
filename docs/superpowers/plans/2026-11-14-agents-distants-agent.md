# Agents d'exécution distants — plan agent (dépôt `spring-boot/APP0000-AGENT`)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** un démon Java autonome qui se connecte au back APP0000 en WebSocket, exécute les scripts autorisés de sa machine, survit aux coupures et aux redémarrages sans perdre ni dupliquer un résultat.

**Architecture :** Java 21 sans framework. `Agent` (point d'entrée) relie : `Configuration`, `ClientServeur` (WebSocket JDK, reconnexion), `Journal` (fichier d'ajout seul, fsync), `Executeur` (lanceur fixe + `setsid`, fichiers de sortie et de code retour), `GardeRepertoires`. L'état durable est le journal ; la mémoire n'en est qu'un cache.

**Tech Stack :** Java 21, `java.net.http.WebSocket`, Jackson (`jackson-databind`), `java.util.logging`, Maven + `maven-shade-plugin` ; tests JUnit 5 + `org.java-websocket:Java-WebSocket` (scope test, faux serveur).

**Spec :** `docs/superpowers/specs/2026-11-14-agents-distants-design.md` du dépôt back (§6, §7). Contrat des messages : section « Global Constraints » de `2026-11-14-agents-distants-back.md`, **à l'identique**.

## Global Constraints

- Dépôt Gitea `spring-boot/APP0000-AGENT` (créé à la Task 1), paquet `com.homelab.agent`, Java 21 (`maven.compiler.release=21`), aucune dépendance d'exécution autre que Jackson.
- Messages JSON : exactement les types et champs du plan back (`BONJOUR … SUSPENSION`), horodatages `Instant.toString()`, `protocole = 1`.
- Configuration `/etc/app0000-agent/agent.properties` : `serveur.url`, `agent.nom`, `agent.jeton.fichier`, `tls.ca` (facultatif, PEM), `scripts.repertoires` (liste séparée par `,`), `journal.repertoire` (défaut `/var/lib/app0000-agent`), `sorties.repertoire` (défaut `/var/log/app0000-agent/runs`), `sorties.purge.jours` (30), `runs.max` (50). Jeton jamais dans `agent.properties`, jamais journalisé.
- Délais : battement **10 s** (ou `battementSecondes` reçu) ; rien reçu du serveur depuis **45 s** ⇒ reconnexion ; reconnexion exponentielle **1 s → 30 s** avec gigue ±20 % ; arrêt : SIGTERM puis SIGKILL après **10 s** ; `finSortie` = fin de stdout + stderr, **24 000** caractères max.
- Jamais `sh -c` avec une chaîne construite : script et arguments passent en `argv`.
- Version : lue du manifeste (`Implementation-Version`), envoyée dans `BONJOUR`.
- Contraintes apprises de l'implémentation du back (PR #31) :
  - `BONJOUR` est envoyé **immédiatement** après l'ouverture : une session sans BONJOUR accepté est fermée au bout de 10 s.
  - Seul un `BATTEMENT` valide maintient la session en vie (les pongs et les autres messages ne comptent pas) : battement obligatoire toutes les 10 s, sinon fermeture à 45 s.
  - Messages entrants plafonnés à 1 MiB côté serveur : au plus **20** résultats dans `BONJOUR.resultats`, les autres envoyés en `FINI` séparés après `BIENVENUE`.
  - Un `FINI` sans `lancementId` ou sans `code` est rejeté par le serveur : ne jamais en produire.
  - Un `ARRETER` pour un lancement inconnu ou déjà fini est ignoré ; le serveur peut envoyer deux fois le même `ARRETER` (idempotent).
  - Les nuls sont écrits explicitement par le serveur (`"motif":null`) ; la lecture doit accepter absent ou nul.
  - JSON de référence : copier à l'identique les constantes de `src/test/java/com/homelab/app/CodecMessagesTest.java` du dépôt back (BONJOUR, FINI avec et sans motif, LANCER) dans `MessagesTest`.
- Français partout (code, journaux, README).

## Review Focus

1. Le même `LANCER` reçu deux fois (renvoi du serveur après coupure) : une seule exécution, et l'agent répond `RECU` puis l'état connu — Task 4.
2. Un script sous un répertoire autorisé mais qui est un lien symbolique vers `/etc/…` : refusé — Task 2.
3. L'agent tué (`kill -9`) pendant un script, redémarré : le script continue, est réadopté, son vrai code retour remonte — Task 3.
4. La machine redémarre (process disparu, fichier de code absent) : `FINI` motif `INTERROMPU`, code `-1` — Task 3.
5. Journal tronqué en fin de fichier (coupure de courant pendant l'écriture) : la dernière ligne illisible est ignorée, le reste est relu — Task 2.

---

### Task 1 : Squelette, configuration, création du dépôt

**Files :**
- Create : `pom.xml`, `src/main/java/com/homelab/agent/Configuration.java`, `src/main/java/com/homelab/agent/Agent.java` (main minimal : charge la configuration, journalise « agent <nom> <version> démarré »), `README.md`, `.gitignore`
- Test : `src/test/java/com/homelab/agent/ConfigurationTest.java`

**Interfaces :**
- Produces : `Configuration.charger(Path fichier) : Configuration` (exception `ConfigurationInvalide` avec message français si `serveur.url` n'est pas `wss://` ou `ws://`, `agent.nom` vide, fichier de jeton absent ou lisible par d'autres que le propriétaire, aucun répertoire de scripts) ; accesseurs `serveur() : URI`, `nom()`, `jeton() : String` (lu du fichier, espaces retirés), `ca() : Optional<Path>`, `repertoiresScripts() : List<Path>`, `repertoireJournal()`, `repertoireSorties()`, `purgeJours()`, `runsMax()` ; `Agent.version() : String` (manifeste, `"dev"` sinon).

- [ ] **Step 1 :** créer le dépôt `spring-boot/APP0000-AGENT` dans Gitea (API, comme pour les PR), le cloner dans `/home/idir/git/APP0000-AGENT`, branche `feat/agent-v1`.
- [ ] **Step 2 : tests rouges** — `ConfigurationTest.configurationComplete`, `urlHttpRefusee`, `jetonLisibleParTousRefuse` (fichier en 644), `valeursParDefaut`.
- [ ] **Step 3 :** `mvn test` ⇒ FAIL ; implémenter ; `mvn test` ⇒ PASS ; `mvn package` produit `target/app0000-agent-<version>.jar` exécutable (`java -jar … --version` affiche la version).
- [ ] **Step 4 :** commit `feat: squelette de l'agent et configuration`.

### Task 2 : Répertoires autorisés et journal

**Files :**
- Create : `GardeRepertoires.java`, `Journal.java`, `EntreeJournal.java`
- Test : `GardeRepertoiresTest.java`, `JournalTest.java`

**Interfaces :**
- Produces :
  - `GardeRepertoires.verifier(String script) : Path` (chemin réel) ou `ScriptRefuse(String raison)` : chemin absolu exigé, `toRealPath()` sous un répertoire autorisé (lui-même en chemin réel), fichier régulier exécutable.
  - `Journal.ouvrir(Path repertoire) : Journal` (relit `journal.log`, ignore une dernière ligne illisible en la journalisant) ; `recu(Lancer l)`, `demarre(String lancementId, long pid, Instant debut, Instant debutProcessus)`, `fini(Fini f)`, `acquitte(String lancementId)` — chaque appel écrit une ligne JSON puis `FileChannel.force(true)` ; `etat(String lancementId) : Optional<EtatLancement>` (`RECU | DEMARRE | FINI | ACQUITTE` + données) ; `nonAcquittes() : List<Fini>` ; `enCours() : List<EtatLancement>` (DEMARRE sans FINI, ou RECU sans DEMARRE) ; `compacter()` (réécrit dans `journal.log.tmp` puis `ATOMIC_MOVE`, en ne gardant que les lancements non acquittés ; appelé à l'ouverture et toutes les heures).

- [ ] **Step 1 : tests rouges** — `GardeRepertoiresTest` : `scriptAutorise`, `cheminRelatifRefuse`, `horsRepertoireRefuse`, `lienSymboliqueVersEtcRefuse` (Review Focus 2), `pointPointRefuse` (`/opt/scripts/../../etc/passwd`), `nonExecutableRefuse`. `JournalTest` : `relectureApresRedemarrage`, `derniereLigneTronqueeIgnoree` (Review Focus 5), `compactageGardeLesNonAcquittes`, `nonAcquittesEtEnCours`.
- [ ] **Step 2–3 :** FAIL puis PASS.
- [ ] **Step 4 :** commit `feat: répertoires autorisés et journal sur disque`.

### Task 3 : Exécution des scripts

**Files :**
- Create : `src/main/resources/lanceur.sh` (copié à côté du jar par l'installateur, et extrait vers `journal.repertoire` au démarrage s'il manque), `Executeur.java`, `ExecutionEnCours.java`
- Test : `ExecuteurTest.java` (vrais scripts `/bin/sh` dans un répertoire temporaire)

**Interfaces :**
- `lanceur.sh` : `#!/bin/sh` ; `fichier_code="$1"; shift; "$@"; code=$?; printf '%s' "$code" > "$fichier_code.tmp" && mv "$fichier_code.tmp" "$fichier_code"; exit "$code"`.
- Produces :
  - `Executeur.lancer(Lancer l, Path script, Consumer<Fini> surFin) : ExecutionEnCours` : `ProcessBuilder("setsid", lanceur, fichierCode, script, args…)`, répertoire = parent du script, environnement = celui de l'agent + `variables`, stdout/stderr redirigés vers `sorties/<runId>-<lancementId>.out|.err`. Délai `timeoutSeconds` ⇒ arrêt du groupe, `FINI` motif `DELAI`. Fin ⇒ code lu dans `fichierCode` ⇒ `surFin(Fini{code, ts, finSortie, motif=null})`.
  - `Executeur.arreter(String lancementId)` : `kill -TERM -<pgid>`, puis `-KILL` après 10 s ; `FINI` motif `ARRETE`.
  - `Executeur.readopter(EtatLancement e, Consumer<Fini> surFin)` : `ProcessHandle.of(pid)` vivant **et** `info().startInstant()` = `debutProcessus` journalisé ⇒ attendre `onExit()` puis lire `fichierCode` ; process absent et `fichierCode` présent ⇒ `FINI` avec ce code ; absent et pas de fichier ⇒ `FINI{code:-1, motif:INTERROMPU}`.
  - `finSortie` : fin de `.out` puis de `.err` séparées par une ligne `--- stderr ---`, tronquée en tête à 24 000 caractères.
  - Purge quotidienne des fichiers de sortie de plus de `sorties.purge.jours`.

- [ ] **Step 1 : tests rouges** — `codeRetourZero`, `codeRetourNonNul`, `variablesEnEnvironnementPasEnArguments` (`ps` non requis : le script affiche `$NOM`, et l'argument contenant `$NOM;rm` reste littéral), `delaiDepasseDonneDELAI`, `arreterTueLeGroupe` (le script lance un `sleep` enfant ; après arrêt, plus aucun process du groupe), `readoptionApresPerteDeLAgent` (Review Focus 3 : lancer, abandonner l'objet `Executeur`, en recréer un, `readopter` ⇒ vrai code), `processDisparuSansCodeDonneINTERROMPU` (Review Focus 4 : pid inexistant), `finSortieTronquee`.
- [ ] **Step 2–3 :** FAIL puis PASS.
- [ ] **Step 4 :** commit `feat: exécution détachée des scripts, délai, arrêt, réadoption`.

### Task 4 : Connexion au serveur et traitement des ordres

**Files :**
- Create : `ClientServeur.java`, `Messages.java` (records + codec Jackson, mêmes noms et champs que le plan back), `Coordinateur.java` (logique d'ordres, testable sans réseau)
- Modify : `Agent.java` (assemble tout, arrêt propre sur SIGTERM : ferme la connexion **sans** tuer les scripts)
- Test : `MessagesTest.java` (mêmes JSON de référence que `CodecMessagesTest` du back), `CoordinateurTest.java`, `ClientServeurTest.java` (faux serveur `org.java_websocket.server.WebSocketServer`)

**Interfaces :**
- Produces :
  - `Coordinateur.bonjour() : Bonjour` (`enCours` = lancements du journal non finis, `resultats` = `journal.nonAcquittes()`), `traiter(MessageServeur m)` :
    - `LANCER` : déjà au journal ⇒ renvoyer `RECU` + (si fini) le `FINI` connu, **sans relancer** ; sinon `journal.recu`, `RECU`, garde ⇒ refus ⇒ `FINI{code:-1, motif:REFUSE, finSortie: raison}` ; plus de `runs.max` en cours ⇒ `FINI{motif:REFUSE, "limite locale atteinte"}` ; sinon `executeur.lancer` puis `journal.demarre` et `DEMARRE`.
    - `ARRETER` : `executeur.arreter` (inconnu ⇒ ignoré).
    - `ACQUITTE` : `journal.acquitte`.
    - `BIENVENUE` / `SUSPENSION` : mémorisés et journalisés (aucune décision locale).
    - Tout `FINI` produit est d'abord écrit au journal, **puis** envoyé si connecté.
  - `ClientServeur.demarrer()` : `HttpClient` (contexte TLS avec `tls.ca` si fourni), en-tête `Authorization: Bearer <jeton>`, à l'ouverture envoie `coordinateur.bonjour()`, battements, chien de garde 45 s, reconnexion exponentielle ; `REFUS` ⇒ journalise la raison et réessaie toutes les 5 min.
  - Au démarrage de l'agent : `readopter` chaque lancement `DEMARRE` du journal **avant** d'ouvrir la connexion.

- [ ] **Step 1 : tests rouges** — `CoordinateurTest` : `lancerDeuxFoisUneSeuleExecution` (Review Focus 1), `scriptRefuseDonneFiniRefuse`, `finiEcritAuJournalAvantEnvoi` (envoi qui échoue ⇒ résultat dans `nonAcquittes`), `bonjourContientLesResultatsNonAcquittes`, `acquitteOublieLeResultat`. `ClientServeurTest` : `envoieBonjourAvecLeJetonEnEntete`, `reconnecteApresCoupureEtRenvoieLesResultats` (le faux serveur ferme pendant un script ; à la reconnexion, `BONJOUR.resultats` contient le `FINI`), `chienDeGardeReconnecteSansMessageDuServeur`, `refusArreteLesTentativesRapides`.
- [ ] **Step 2–3 :** FAIL puis PASS.
- [ ] **Step 4 :** commit `feat: connexion au serveur, ordres, résultats garantis`.

### Task 5 : Paquetage, installation, CI

**Files :**
- Create : `packaging/app0000-agent.service`, `packaging/agent.properties.exemple`, `packaging/installer.sh`, `.gitea/workflows/ci.yaml`, `.gitea/workflows/release.yaml`
- Modify : `README.md` (installation, configuration, journal, dépannage)

**Interfaces :**
- Unité systemd : `User=app0000-agent`, `ExecStart=/usr/bin/java -jar /opt/app0000-agent/app0000-agent.jar /etc/app0000-agent/agent.properties`, `Restart=always`, `RestartSec=5`, **`KillMode=process`**, `StateDirectory=app0000-agent`, `LogsDirectory=app0000-agent`.
- `installer.sh <jar>` (root) : crée l'utilisateur système, `/opt/app0000-agent` (jar + `lanceur.sh` en 755), `/etc/app0000-agent` (exemple en 640, fichier `jeton` vide en 600), installe l'unité, `systemctl daemon-reload`, n'active pas tant que la configuration n'est pas remplie (message en français).
- CI : `ci.yaml` (push hors main) `mvn -B verify` dans un pod Maven (même mécanique `kubectl run` que le back, sans Kaniko) ; `release.yaml` (tag `v*`) construit le jar et le publie en release Gitea.

- [ ] **Step 1 :** écrire les fichiers ; `shellcheck packaging/installer.sh src/main/resources/lanceur.sh` (si disponible) sans erreur.
- [ ] **Step 2 :** vérification manuelle sur une machine de test (VM ou le pod `sshd-charge`) : installer, déclarer l'agent dans l'UI/API, coller le jeton, `systemctl start app0000-agent`, l'agent passe « en ligne » ; un job `AGENT` `/opt/scripts/ok.sh` passe `DONE_OK` ; couper le réseau (`iptables` ou arrêt du port-forward) pendant un `sleep 60`, rétablir : le résultat remonte, la chaîne avance ; `systemctl restart app0000-agent` pendant un script : le script finit, son code remonte. Consigner le résultat dans le README (« Vérifié le … »).
- [ ] **Step 3 :** commit `feat: paquetage systemd, installateur, CI`, pousser, ouvrir la PR Gitea.
