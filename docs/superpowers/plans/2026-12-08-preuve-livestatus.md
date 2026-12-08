# Preuve Livestatus : plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Thruk 3.34 affiche un hôte et un service servis par Guetteur, sans aucune modification de Thruk.

**Architecture:** une application Spring Boot minimale avec un serveur TCP Livestatus qui sert des données fixes en mémoire. Les requêtes à prendre en charge ne sont pas devinées : chaque requête refusée à Thruk est ajoutée au jeu de tests, puis corrigée. Ni Redis ni PostgreSQL dans ce plan.

**Tech Stack:** Java 25, Spring Boot 4.2, Jackson, JUnit 5. Référence : Thruk 3.34 seul.

**Spec:** `docs/superpowers/specs/2026-12-08-guetteur-design.md` (sections 9, 13 et 14)

## Global Constraints

- Code, commentaires et messages en français.
- Paquet racine `com.homelab.guetteur`.
- Port Livestatus 6558, lié à `127.0.0.1` par défaut : le protocole n'a ni authentification ni chiffrement.
- Une table, une colonne ou un en-tête inconnu produit une erreur qui le nomme, jamais un résultat vide silencieux.
- Les captures proviennent d'une configuration de démonstration : aucune donnée de l'entreprise dans le dépôt.
- Branche `preuve-livestatus`. Aucun envoi vers un dépôt distant.

## Review Focus

1. Sortie de plugin accentuée : la longueur annoncée par `fixed16` est comptée en octets (tâche 5).
2. Client qui n'envoie jamais la ligne vide : la connexion est fermée après 10 s (tâche 5).
3. Requête de plus de 1 Mio : refusée sans épuiser la mémoire (tâche 5).
4. Colonne ou en-tête apparu avec une autre version de Thruk : erreur 400 qui le nomme et trace dans le journal (tâches 3 et 4).
5. Valeur avec des caractères spéciaux : `=` compare littéralement, une expression invalide avec `~~` donne 400 (tâche 4).

---

### Task 1: Squelette Guetteur

**Files:**
- Delete: `src/`, `k8s/`, `.gitea/`, `scripts/`, `docs/` sauf les deux fichiers Guetteur sous `docs/superpowers/`
- Modify: `pom.xml`, `Dockerfile`, `CLAUDE.md`
- Create: `src/main/java/com/homelab/guetteur/GuetteurApplication.java`, `src/main/resources/application.properties`
- Test: `src/test/java/com/homelab/guetteur/GuetteurApplicationTest.java`

**Interfaces:**
- Produces: un projet qui compile et dont les tests passent. Dépendances : `spring-boot-starter`, `spring-boot-starter-jackson`, `spring-boot-starter-test`. Même parent Maven qu'APP0000, `artifactId` `guetteur`.

Le code d'APP0000 reste consultable dans `/home/idir/git/APP0000` pour les plans suivants.

- [ ] **Step 1:** `git switch -c preuve-livestatus`, puis commiter la conception et ce plan.
- [ ] **Step 2:** Supprimer les fichiers listés et réduire `pom.xml`. Retirer du `Dockerfile` ce qui concerne APP0000. Réécrire `CLAUDE.md` : projet, commandes `mvn test` et `mvn package`, renvoi à la conception.
- [ ] **Step 3:** Écrire le test `@SpringBootTest` avec une méthode vide `contexteDemarre()`, et la classe `GuetteurApplication`.
- [ ] **Step 4:** Run: `mvn test`. Expected: `Tests run: 1, Failures: 0`. Puis `grep -ri app0000 pom.xml Dockerfile src` ne renvoie rien.
- [ ] **Step 5:** Commit `chore: squelette Guetteur`.

### Task 2: Référence sans Naemon

**Files:**
- Create: `src/main/resources/livestatus/colonnes.json`, `src/main/resources/livestatus/statut-reference.json`

**Interfaces:**
- Produces: `colonnes.json`, un objet table vers `{colonne: type}`. `statut-reference.json`, un objet colonne vers valeur pour la ligne `status`.

Naemon est retiré par décision du porteur du projet. Les colonnes et leurs types sont tirés de `/usr/share/thruk/lib/Thruk/Backend/Provider/Livestatus.pm` (Thruk 3.34 installé). Les requêtes réelles sont relevées à la tâche 6, en branchant Thruk sur Guetteur.

- [ ] **Step 1:** Relever dans `Livestatus.pm` les colonnes de chaque table demandée et écrire les deux fichiers.
- [ ] **Step 2:** Commit `feat: colonnes Livestatus attendues par Thruk`.

### Task 3: Analyse des requêtes

**Files:**
- Create: `src/main/java/com/homelab/guetteur/livestatus/{Demande,Requete,Commande,Stat,ErreurLql,Analyseur}.java`
- Test: `src/test/java/com/homelab/guetteur/livestatus/AnalyseurTest.java`

**Interfaces:**
- Produces:
  - `sealed interface Demande permits Requete, Commande`
  - `record Requete(String table, List<String> colonnes, Predicate<Map<String,Object>> filtre, List<Stat> stats, Set<String> colonnesCitees, Map<String,String> entetes)`
  - `record Commande(String ligne)`
  - `record Stat(String agregat, String colonne, Predicate<Map<String,Object>> filtre)` : `agregat` nul pour un comptage, sinon `sum`, `min`, `max`, `avg`
  - `class ErreurLql extends RuntimeException { int code(); }`
  - `static Demande Analyseur.analyser(List<String> lignes)`

En-têtes admis : `Columns`, `Filter`, `And`, `Or`, `Negate`, `Stats`, `StatsAnd`, `StatsOr`, `StatsNegate`, `Sort`, `Limit`, `Offset`, `ResponseHeader`, `OutputFormat`, `ColumnHeaders`, `KeepAlive`, `AuthUser`, `Localtime`, plus tout autre en-tête présent dans la capture. Opérateurs : `= != < > <= >= ~ !~ =~ !=~ ~~ !~~`. `Filter` empile un prédicat ; `And: n` et `Or: n` dépilent `n` prédicats ; les prédicats restants sont réunis par un « et ».

- [ ] **Step 1:** Écrire les tests :
  ```java
  @Test void orCombineLesDeuxDerniersFiltres() {
      var r = (Requete) Analyseur.analyser(List.of("GET services", "Columns: description",
              "Filter: state = 1", "Filter: state = 2", "Or: 2"));
      assertTrue(r.filtre().test(Map.of("state", 2)));
      assertFalse(r.filtre().test(Map.of("state", 0)));
  }
  @Test void enteteInconnuEstNomme() {
      var e = assertThrows(ErreurLql.class,
              () -> Analyseur.analyser(List.of("GET hosts", "Inconnu: 1")));
      assertEquals(400, e.code());
      assertTrue(e.getMessage().contains("Inconnu"));
  }
  @Test void commandeReconnue() {
      assertInstanceOf(Commande.class,
              Analyseur.analyser(List.of("COMMAND [1] SCHEDULE_FORCED_SVC_CHECK;h;s;1")));
  }
  ```
  Ajouter un test paramétré `toutesLesRequetesCapturees()` : chaque fichier de `lql/requetes` s'analyse sans exception.
- [ ] **Step 2:** Run: `mvn test -Dtest=AnalyseurTest`. Expected: échec de compilation.
- [ ] **Step 3:** Implémenter `Analyseur`.
- [ ] **Step 4:** Run: `mvn test -Dtest=AnalyseurTest`. Expected: PASS.
- [ ] **Step 5:** Commit `feat: analyse des requêtes Livestatus`.

### Task 4: Données de démonstration et exécution

**Files:**
- Create: `src/main/java/com/homelab/guetteur/livestatus/{Table,Donnees,Resultat,Executeur}.java`
- Test: `src/test/java/com/homelab/guetteur/livestatus/ExecuteurTest.java`

**Interfaces:**
- Consumes: `Requete`, `Stat`, `ErreurLql`.
- Produces:
  - `record Table(String nom, Set<String> colonnes, List<Map<String,Object>> lignes)`
  - `Optional<Table> Donnees.table(String nom)` (composant Spring)
  - `record Resultat(List<String> colonnes, List<List<Object>> lignes, int total)` : `total` compte les lignes avant `Limit`
  - `static Resultat Executeur.executer(Requete requete, Table table)`

`Donnees` lit `colonnes.json` : chaque ligne reçoit la valeur par défaut de son type (`string` : `""`, `int` et `time` : `0`, `float` : `0.0`, `list` : `[]`, `dict` : `{}`), puis les valeurs de démonstration. Hôte `guetteur-demo` UP, service `ping` OK avec la sortie `PING OK - démonstration`, tous deux `has_been_checked` à 1. La ligne `status` vient de `statut-reference.json`. La table `columns` reflète `colonnes.json`.

- [ ] **Step 1:** Écrire les tests :
  ```java
  @Test void compteLesServicesParEtat() {
      var r = executer("GET services", "Stats: state = 0", "Stats: state = 2");
      assertEquals(List.of(List.of(1, 0)), r.lignes());
  }
  @Test void colonneInconnueEstNommee() {
      var e = assertThrows(ErreurLql.class, () -> executer("GET hosts", "Columns: absente"));
      assertEquals(400, e.code());
      assertTrue(e.getMessage().contains("absente"));
  }
  @Test void egaliteEstLitterale() {
      assertEquals(0, executer("GET hosts", "Columns: name", "Filter: name = guetteur.*").total());
  }
  @Test void expressionInvalideRefusee() {
      var e = assertThrows(ErreurLql.class, () -> executer("GET hosts", "Filter: name ~~ ["));
      assertEquals(400, e.code());
  }
  ```
  `executer(String...)` analyse les lignes, cherche la table dans `Donnees` (404 si absente) et appelle `Executeur`. Ajouter `toutesLesRequetesCaptureesSExecutent()`.
- [ ] **Step 2:** Run: `mvn test -Dtest=ExecuteurTest`. Expected: FAIL.
- [ ] **Step 3:** Implémenter : validation de `colonnesCitees`, filtre, tri, `Offset`, `Limit`, `Stats` avec regroupement par `Columns`.
- [ ] **Step 4:** Run: `mvn test -Dtest=ExecuteurTest`. Expected: PASS.
- [ ] **Step 5:** Commit `feat: exécution des requêtes sur les données de démonstration`.

### Task 5: Serveur TCP

**Files:**
- Create: `src/main/java/com/homelab/guetteur/livestatus/{Format,ServeurLivestatus,LivestatusProperties,ConfigurationLivestatus}.java`
- Modify: `src/main/resources/application.properties`
- Test: `src/test/java/com/homelab/guetteur/livestatus/ServeurLivestatusTest.java`

**Interfaces:**
- Consumes: `Analyseur`, `Donnees`, `Executeur`, `Resultat`.
- Produces:
  - `static byte[] Format.ecrire(int code, byte[] corps, boolean fixed16)` : l'en-tête vaut `String.format("%3d %11d\n", code, corps.length)`
  - `static byte[] Format.corps(Resultat r, Map<String,String> entetes)` : `csv`, `json` et `wrapped_json`, de forme attendue par `Livestatus.pm` de Thruk
  - `ServeurLivestatus(InetSocketAddress adresse, Donnees donnees, Duration delaiLecture)` implémentant `AutoCloseable`, avec `int port()`, un thread virtuel par connexion
  - Réglages `guetteur.livestatus.adresse=127.0.0.1`, `guetteur.livestatus.port=6558`, `guetteur.livestatus.delai-lecture=10s`

- [ ] **Step 1:** Écrire les tests, sur un port libre (`port 0`) :
  - `longueurEnOctetsAvecAccents` : la longueur de l'en-tête égale le nombre d'octets reçus après les 16 premiers, pour la sortie `PING OK - démonstration`.
  - `deuxRequetesAvecKeepAlive` : deux réponses `200` sur la même connexion.
  - `tableInconnue` : `GET rien` répond `404`.
  - `connexionMuetteFermee` : avec un délai de 200 ms, la lecture renvoie `-1` en moins de 2 s.
  - `requeteTropGrosseRefusee` : plus de 1 Mio sans ligne vide donne `400`, puis la fermeture.
  - `commandeAccepteeEtTracee` : `COMMAND` ne reçoit aucune réponse et écrit un avertissement `commande non prise en charge`.
- [ ] **Step 2:** Run: `mvn test -Dtest=ServeurLivestatusTest`. Expected: FAIL.
- [ ] **Step 3:** Implémenter. Toute `ErreurLql` est journalisée en `WARN` avec le message `LQL non pris en charge : …`.
- [ ] **Step 4:** Run: `mvn test`. Expected: tous les tests passent.
- [ ] **Step 5:** Commit `feat: serveur Livestatus`.

### Task 6: Preuve avec Thruk

**Files:**
- Create: `docs/preuve-livestatus.md`

- [ ] **Step 1:** Run: `mvn spring-boot:run`. Dans `thruk_local.conf`, remplacer le backend par `peer = 127.0.0.1:6558`.
- [ ] **Step 2:** Parcourir : vue tactique, hôtes, services, détail de l'hôte et du service, informations sur le processus et de performance, journal d'événements, recherche. Attendu : backend en vert, `guetteur-demo` UP, `ping` OK, aucune erreur dans `thruk.log`, aucune ligne `LQL non pris en charge` dans Guetteur.
- [ ] **Step 3:** Pour chaque requête refusée : l'ajouter au jeu de capture, voir le test échouer, corriger, recommencer l'étape 2.
- [ ] **Step 4:** Consigner dans `docs/preuve-livestatus.md` le résultat, les écrans vérifiés, les écarts restants et le verdict sur l'approche A.
- [ ] **Step 5:** Commit `docs: preuve Livestatus avec Thruk`.

---

## Plans suivants

Chacun sera écrit après la fin du précédent.

| N° | Plan | Contenu |
|---|---|---|
| 2 | Configuration | lecture des fichiers `.cfg`, héritage, groupes, découpage des commandes |
| 3 | Worker | protocole, exécution des plugins, mesure du débit |
| 4 | Ordonnancement | Redis, étalement, échéances, deux instances |
| 5 | États | SOFT et HARD, parents, périodes, flapping, dépendances, résultats passifs et fraîcheur |
| 6 | Alertes | notifications, escalades |
| 7 | Exploitation | acquittements, downtimes, commentaires, historique, commandes Thruk, mesures |
| 8 | Charge et bascule | 2 000 résultats/s, chien de garde, marche en parallèle |
