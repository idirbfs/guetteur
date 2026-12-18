# Configuration versionnée en base : plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Enregistrer en base chaque version des fichiers `.cfg` déposés sur un NAS, programmer leur activation par un appel HTTP, et appliquer à chaud sur toutes les instances le même ensemble actif, avec retour arrière.

**Architecture:** Un nouveau paquet `com.homelab.guetteur.versionnee` : un scrutateur lit le NAS chaque minute et crée des lots en base ; un activateur (instance cheffe, verrou Redis) valide puis écrit une ligne « ensemble actif » ; chaque instance suit cette ligne, régénère les `.cfg` dans un répertoire local et appelle le rechargement à chaud existant (`ConfigurationGuetteur.recharger`). Un serveur HTTP minimal du JDK reçoit les annonces, les annulations et les retours arrière.

**Tech Stack:** Java 25, Spring Boot 4.2, JdbcClient + Flyway (PostgreSQL ; H2 en test), Lettuce (via `Verrou`), `com.sun.net.httpserver`, Jackson 3 (`tools.jackson.databind.json.JsonMapper`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-18-configuration-versionnee-design.md`

## Global Constraints

- Code, commentaires, messages et noms en français, comme le reste du dépôt. Paquet racine `com.homelab.guetteur`.
- Fonction **désactivée par défaut** : sans `guetteur.versionnee.racine`, rien ne change (`guetteur.configuration` lu comme aujourd'hui).
- Scrutation toutes les **minutes** ; un fichier n'est pris en compte qu'à **empreinte identique sur deux scans de suite** (SHA-256 du texte normalisé).
- Normalisation : fins de ligne unifiées en `\n`, espaces de fin de ligne retirés, lignes vides retirées. L'indentation en tête est conservée.
- Annonce valable **1 heure** par défaut. Activateur : relecture toutes les **5 s**. Suivi de l'ensemble actif par les instances : toutes les **5 s**.
- Un seul scrutateur/activateur à la fois : verrou Redis (classe `secours.Verrou`, clé `guetteur:configuration:chef`). Panne Redis : personne ne scrute, la configuration en place reste. Sans Redis et `partage.total` à 1 : l'instance est cheffe.
- Un lot est validé comme `Verification.executer` (ensemble complet, toutes applications) à la création **et de nouveau à l'activation**. Un refus laisse l'ancien ensemble actif.
- Un NAS illisible, une racine absente ou un dossier d'application sans `.cfg` est une erreur journalisée, **jamais** une suppression.
- Authentification : en-tête `Authorization: Bearer <jeton>`, un jeton par application (fichier `application;empreinte-sha256`), TLS obligatoire hors de la boucle locale.
- Les secrets des `.cfg` (`$USERn$`) sont stockés **en clair** dans cette première version (décision reportée par l'utilisateur) : le dire dans la documentation.
- Pas de purge des anciennes versions.
- Le dépôt contient des fichiers non suivis étrangers à ce travail (`docs/exploitation/architecture-*`, `guide-architecture-guetteur.md`) : ne jamais faire `git add -A`, ajouter les fichiers un par un.
- Maven exige le JDK 25 : préfixer les commandes par `JAVA_HOME=$HOME/.local/jdk25dl/jdk-25.0.5.1+2`.

## Review Focus

1. **NAS démonté ou dossier vide** : un scan ne crée aucun lot et ne retire aucune supervision (test en Task 3).
2. **Retour arrière défait par la scrutation** : le NAS contient encore le contenu récent après un retour arrière ; la scrutation ne doit pas le réactiver (test en Task 3, table `config_observation`).
3. **Fichier à moitié écrit** : un état qui change entre deux scans n'est pas retenu (test en Task 3).
4. **Un lot valable seul qui échoue avec l'état actuel des autres applications au moment de l'activation** : il passe ECHEC, l'ancien reste, les autres lots échus s'activent (test en Task 4).
5. **Jeton d'une autre application ou absent** : refusé sans rien changer en base (test en Task 6).

## Écarts avec la spec (à reporter dans la spec en Task 8)

- Table `config_observation` (application, empreinte de l'état observé sur le NAS) en plus des quatre tables prévues : sans elle, un retour arrière serait défait au scan suivant.
- Statuts de lot : PROGRAMME, ACTIF, REMPLACE, REFUSE, ECHEC, ANNULE. L'attente de fichiers et l'expiration sont des statuts de l'**annonce** (OUVERTE, RATTACHEE, EXPIREE). Un lot ACTIF remplacé par un lot activé plus récent passe REMPLACE.
- Origine d'un lot : ANNONCE, SCRUTATION ou RETOUR (retour arrière).
- Dates en secondes epoch UTC (`bigint`), comme `notification.cree_le`.

## Structure des fichiers

Créés dans `src/main/java/com/homelab/guetteur/versionnee/` (tests miroirs dans `src/test/java/...`) :

| Fichier | Responsabilité |
|---|---|
| `Texte.java` | normalisation et empreinte |
| `FichierDecoupe.java` | découpage d'un `.cfg` en objets, régénération |
| `Lot.java`, `Annonce.java`, `Ensemble.java`, `Statut.java`, `Origine.java` | types de données |
| `DepotVersions.java` | tout l'accès SQL |
| `ValidationEnsemble.java`, `ValidateurEnsemble.java` | validation d'un ensemble |
| `Materialiseur.java` | écrit un ensemble en répertoire de `.cfg` |
| `Scrutateur.java` | NAS vers versions et lots |
| `Activateur.java` | lots échus vers ligne d'ensemble actif |
| `Suiveur.java` | ensemble actif vers répertoire local et rechargement |
| `JetonsApplications.java`, `ServeurConfiguration.java` | HTTP |

Créés : `src/main/resources/db/migration/V4__configuration_versionnee.sql`, `src/main/java/com/homelab/guetteur/ConfigurationVersionnee.java` (câblage Spring), `docs/configuration-versionnee.md`.
Modifiés : `ConfigurationGuetteur.java`, `GuetteurProperties.java`, `distant/Jeton.java`, `application.properties`, `CLAUDE.md`, `PartageDemarrageTest.java`.

---

### Task 1: Normalisation et découpage d'un fichier

**Files:**
- Create: `versionnee/Texte.java`, `versionnee/FichierDecoupe.java`
- Test: `versionnee/TexteTest.java`, `versionnee/FichierDecoupeTest.java`

**Interfaces:**
- Produces : `Texte.normaliser(String) -> String`, `Texte.empreinte(String normalise) -> String` (SHA-256 en 64 hexadécimaux minuscules).
- Produces : `record FichierDecoupe(List<ObjetCfg> objets, Map<String,String> ressources)` avec `record ObjetCfg(String type, Map<String,String> directives)` ; `static FichierDecoupe decouper(String texte)` lève `ErreurConfiguration` ; `String regenerer()`. Sérialisable par `JsonMapper` (records publics).

- [ ] **Step 1: Tests de `Texte`** — `normaliser("a \r\n\r\n\r\nb\t\r\n")` vaut `"a\nb\n"` ; deux textes qui ne diffèrent que par fins de ligne, espaces de fin et lignes vides ont la même `empreinte(normaliser(...))` ; un texte qui diffère par une directive a une empreinte différente ; l'empreinte fait 64 caractères `[0-9a-f]`.
- [ ] **Step 2: Tests de `FichierDecoupe`** :
  - `decouperLitObjetsEtRessources` : un texte avec `# commentaire`, `; commentaire`, `$USER1$=/usr/lib/nagios/plugins`, un `define host {...}` dont une directive porte un commentaire en fin de ligne (`check_interval 5 ; vérif`) et une directive sans valeur → `ressources` = `{"$USER1$": "/usr/lib/nagios/plugins"}`, valeur de `check_interval` = `"5"`, la directive sans valeur est `""`. Le point-virgule échappé `\;` reste dans la valeur.
  - `regenererPuisDecouperRedonneLeMemeContenu` : `decouper(f.regenerer()).equals(f)`.
  - `leChargeurDonneLaMemeConfigurationSurLeTexteOriginalEtRegenere` : écrire l'original dans un `@TempDir`, le régénéré dans un autre, `ChargeurConfiguration.charger` sur chacun, `assertEquals` des deux `Configuration` (exemple avec commande, hôte, service, `use` et modèle `register 0`).
  - `uneDefinitionNonFermeeEstRefusee`, `uneLigneHorsDefinitionEstRefusee` → `ErreurConfiguration`.
- [ ] **Step 3: Lancer, constater l'échec** — `JAVA_HOME=... mvn -q test -Dtest='TexteTest,FichierDecoupeTest'` ; attendu : erreur de compilation (classes absentes).
- [ ] **Step 4: Implémenter `Texte`** (méthodes statiques, classe finale à constructeur privé).
- [ ] **Step 5: Implémenter `FichierDecoupe`** en reprenant exactement la grammaire de `ChargeurConfiguration.lire` (lignes 112-150) : ligne vide ou commençant par `#` ou `;` ignorée ; coupure au premier `;` non précédé de `\` ; `define <type> {` ouvre, `}` ferme ; une ligne `$USERn$ = valeur` hors définition est une ressource ; une directive est le premier mot puis le reste (`""` s'il n'y en a pas) ; une même directive répétée garde la dernière valeur. Ne **pas** valider les noms de directives (le chargeur le fera). `regenerer()` écrit `define type {`, une directive par ligne indentée de quatre espaces, `}`, puis les ressources sous la forme `$USERn$=valeur`.
- [ ] **Step 6: Lancer les tests, constater le succès.**
- [ ] **Step 7: Commit** — `git add` des quatre fichiers ; message `feat: normalisation et découpage des fichiers de configuration`.

---

### Task 2: Migration V4 et dépôt SQL

**Files:**
- Create: `db/migration/V4__configuration_versionnee.sql`, `versionnee/{Lot,Annonce,Ensemble,Statut,Origine,DepotVersions}.java`
- Test: `versionnee/DepotVersionsTest.java` (base `Base.memoire()`)

**Interfaces:**
- Consumes : `Base.sql() -> JdbcClient` ; `FichierDecoupe` (Task 1).
- Produces :
  - `enum Statut { PROGRAMME, ACTIF, REMPLACE, REFUSE, ECHEC, ANNULE }`, `enum Origine { ANNONCE, SCRUTATION, RETOUR }`, `enum StatutAnnonce { OUVERTE, RATTACHEE, EXPIREE }`.
  - `record Lot(long id, String application, Origine origine, long activation, Statut statut, long creeLe, String raison, Map<String,Long> fichiers)` (`fichiers` : chemin vers identifiant de version ; un fichier absent du lot n'y figure pas).
  - `record Annonce(long id, String application, long activation, long expireLe, StatutAnnonce statut, Long lot)`, `record Ensemble(long numero, long instant, List<Long> lots)`.
  - `DepotVersions(Base base)` avec :
    `long version(String application, String chemin, String empreinte, FichierDecoupe contenu, long instant)` (idempotente) ;
    `FichierDecoupe contenu(long version)` ;
    `long creerLot(String application, Origine o, long activation, Statut s, Map<String,Long> fichiers, String raison, long instant)` ;
    `long copierLot(long source, long activation, long instant)` (origine RETOUR, statut PROGRAMME) ;
    `Optional<Lot> lot(long id)`, `List<Lot> lots(String application)` (plus récent d'abord) ;
    `void statut(long lot, Statut s, String raison)` ;
    `int remplacerProgrammes(String application, long activation, long sauf)` ;
    `long annoncer(String application, long activation, long instant, long expiration)` (une annonce OUVERTE plus ancienne de la même application passe EXPIREE) ;
    `Optional<Annonce> annonceOuverte(String application, long maintenant)` ; `void rattacher(long annonce, long lot)` ; `int expirer(long maintenant)` ;
    `Optional<String> observation(String application)`, `void observer(String application, String empreinteEtat, long instant)` ;
    `long nouvelEnsemble(Collection<Long> lots, long instant)` (numéro = précédent + 1, ou 1) ; `Optional<Ensemble> ensembleActif()` ; `Map<String,Lot> ensembleCourant()` (application vers lot de la dernière ligne).
  - Les tables n'ont **pas** de colonne `replica` : elles sont communes à toutes les instances.

- [ ] **Step 1: Écrire `DepotVersionsTest`** avec ces tests : `uneVersionIdentiqueRendLeMemeIdentifiant` ; `leContenuSeRelitTelQuEnregistre` ; `creerLotEtRelire` (fichiers, statut, origine) ; `remplacerProgrammesNeToucheQueLesPostérieursOuEgauxDeLaMemeApplication` (lots à J-1, J, J+1 : seuls J et J+1 passent REMPLACE ; un lot d'une autre application et le lot `sauf` restent) ; `copierLotReprendLesFichiersEtPasseEnRetour` ; `uneNouvelleAnnonceExpireLAncienne` ; `annonceOuverteIgnoreLesExpireesEtLesRattachees` ; `expirerMarqueLesAnnoncesDepassees` ; `observationSeLitEtSeMetAJour` ; `lesNumerosDEnsembleCroissentEtEnsembleCourantRendUnLotParApplication`.
- [ ] **Step 2: Lancer, constater l'échec** (`-Dtest=DepotVersionsTest`).
- [ ] **Step 3: Écrire `V4__configuration_versionnee.sql`** avec `config_fichier_version` (unicité application+chemin+empreinte, contenu en `text` contenant du JSON), `config_lot`, `config_lot_fichier`, `config_annonce`, `config_observation`, `config_actif` (numéro `bigint generated by default as identity`, lots en `text` JSON ou table fille). Syntaxe compatible PostgreSQL et H2 mode PostgreSQL, comme `V3__notification.sql`.
- [ ] **Step 4: Implémenter types et `DepotVersions`** avec `JdbcClient` et un `JsonMapper` pour le contenu découpé. Une insertion en double de version se règle par la contrainte d'unicité (relire l'identifiant existant), pas par un verrou.
- [ ] **Step 5: Lancer, constater le succès** ; lancer aussi `mvn -q test -Dtest='SuiviTest,JournalTest'` pour vérifier que la migration V4 ne casse pas les autres tests de base.
- [ ] **Step 6: Commit** — fichiers du paquet, la migration et le test ; message `feat: tables et dépôt de la configuration versionnée`.

---

### Task 3: Scrutateur

**Files:**
- Create: `versionnee/{ValidationEnsemble,Scrutateur}.java`
- Test: `versionnee/ScrutateurTest.java`

**Interfaces:**
- Consumes : `DepotVersions`, `FichierDecoupe`, `Texte` (Tasks 1-2).
- Produces : `@FunctionalInterface interface ValidationEnsemble { Optional<String> refus(Map<String,Lot> ensemble); }` (vide : accepté ; sinon la raison).
- Produces : `Scrutateur(Path racine, DepotVersions depot, ValidationEnsemble validation, BooleanSupplier chef, LongSupplier horloge, Duration validiteAnnonce)` ; `void scruter(boolean exigerStabilite)`.

Comportement de `scruter` : sort tout de suite si `chef` rend faux ou lève une exception (journalisée) ; appelle `depot.expirer(maintenant)` ; une application est un sous-dossier direct de `racine`, ses fichiers sont ses `.cfg` (récursifs, chemin relatif au dossier de l'application) ; l'état d'une application est la liste triée (chemin, empreinte) ; avec `exigerStabilite`, un état n'est retenu que s'il est identique à celui du scan précédent (gardé en mémoire) ; un état égal à `depot.observation` ne crée rien ; sinon : versions enregistrées, `observer(...)`, lot créé avec activation = date de l'annonce ouverte (origine ANNONCE, annonce rattachée) ou `maintenant` (origine SCRUTATION), puis validation de l'ensemble courant dont le lot remplace celui de l'application : refus donne un lot REFUSE avec la raison, sinon PROGRAMME et `remplacerProgrammes(application, activation, lot)`. Un découpage en erreur donne un lot REFUSE (fichiers découpables seulement) avec la raison. Racine illisible ou dossier d'application sans `.cfg` : journaliser, ne rien créer.

- [ ] **Step 1: Écrire `ScrutateurTest`** (`@TempDir` pour la racine, `Base.memoire()`, horloge réglable, validation qui accepte, `chef` réglable) :
  - `lePremierPassageSansStabiliteImporteTout` : deux applications, `scruter(false)` crée un lot PROGRAMME à la date de l'horloge par application.
  - `avecStabiliteUnFichierNeEstRetenuQuAuDeuxiemePassage` : `scruter(true)` ne crée rien, le second passage crée le lot.
  - `unFichierQuiChangeEntreDeuxPassagesNEstPasRetenu` (Review Focus 3).
  - `lEtatIdentiqueNeCreePasDeNouveauLot` ; `uneModificationCreeUnNouveauLot`.
  - `uneRacineAbsenteOuUnDossierSansCfgNeCreeRienEtNeRetireRien` (Review Focus 1) : après un lot existant, vider le dossier de l'application puis scruter deux fois ne crée aucun lot.
  - `uneAnnonceDonneLaDateEtEstRattachee` : `depot.annoncer("web", J, ...)`, déposer, deux scans : lot ANNONCE à la date J, annonce RATTACHEE.
  - `unLotPlusRecentRemplaceLesProgrammesPosterieurs`.
  - `unEnsembleRefuseEnregistreUnLotRefuseAvecLaRaison` et `uneErreurDeDecoupageEnregistreUnLotRefuse`.
  - `unRetourEnArriereNEstPasDefaitParLaScrutation` (Review Focus 2) : état A puis B scrutés, `copierLot` du lot A, scans suivants : aucun nouveau lot alors que le NAS contient B.
  - `sansChefOuAvecChefEnPanneNeScrutePas` (le fournisseur lève une `RuntimeException` : aucune exception ne sort, aucun lot).
- [ ] **Step 2: Lancer, constater l'échec.**
- [ ] **Step 3: Implémenter `Scrutateur`.** L'empreinte de l'état d'une application est `Texte.empreinte` de la concaténation triée `chemin:empreinte` ; la lecture des fichiers se fait en UTF-8.
- [ ] **Step 4: Lancer, constater le succès.**
- [ ] **Step 5: Commit** — `feat: scrutation du NAS et création des lots`.

---

### Task 4: Matérialisation, validation et activation

**Files:**
- Create: `versionnee/{Materialiseur,ValidateurEnsemble,Activateur}.java`
- Test: `versionnee/MaterialiseurTest.java`, `versionnee/ActivateurTest.java`

**Interfaces:**
- Consumes : `DepotVersions`, `Lot`, `ValidationEnsemble`.
- Produces : `Materialiseur(DepotVersions depot)` avec `void ecrire(Map<String,Lot> ensemble, Path destination)` : écrit `<destination>/<application>/<chemin>` avec `FichierDecoupe.regenerer()`, crée les dossiers, ne crée rien pour un fichier absent.
- Produces : `ValidateurEnsemble(DepotVersions depot, Materialiseur m, Function<Path,Optional<String>> verifierRepertoire)` implémente `ValidationEnsemble` : écrit l'ensemble dans un répertoire temporaire, appelle la fonction, supprime le répertoire.
- Produces : `Activateur(DepotVersions depot, ValidationEnsemble validation, BooleanSupplier chef, LongSupplier horloge)` ; `void activer()`.

Comportement de `activer` : sans chef, ne fait rien. Pour chaque application, le **lot éligible** est le lot PROGRAMME ou ACTIF d'activation `<= maintenant`, d'activation puis d'identifiant les plus grands. On part de `ensembleCourant()` ; pour chaque lot éligible qui n'y est pas déjà, par activation croissante : valider l'ensemble avec ce lot ajouté ; accepté, on le garde ; refusé, il passe ECHEC avec la raison. Si l'ensemble retenu diffère de l'ensemble courant : `nouvelEnsemble`, les lots retenus passent ACTIF et les anciens lots ACTIF remplacés passent REMPLACE. Sans changement, aucune ligne n'est écrite.

- [ ] **Step 1: `MaterialiseurTest`** : l'arborescence écrite contient exactement les fichiers du lot, le contenu égale `regenerer()`, un fichier absent du lot n'est pas écrit.
- [ ] **Step 2: `ActivateurTest`** (horloge réglable, validation configurable) : `unLotEchuDevientActifEtEcritLEnsemble1` ; `unLotFuturNEstPasActive` ; `deuxApplicationsAvecDeuxDatesSActiventChacuneALaSienne` ; `unLotQuiEchoueAvecLEtatDesAutresPasseEchecEtLAncienResteActif` (Review Focus 4 : la validation refuse quand l'ensemble contient le lot B) ; `lesLotsValidesEchusSActiventMemeSiUnAutreEchoue` ; `lAncienLotActifDevientRemplace` ; `sansChangementAucuneNouvelleLigne` ; `sansChefRienNeChange`.
- [ ] **Step 3: Lancer, constater l'échec.**
- [ ] **Step 4: Implémenter les trois classes.** `ValidateurEnsemble` utilise `Files.createTempDirectory` et supprime ensuite récursivement.
- [ ] **Step 5: Lancer, constater le succès.**
- [ ] **Step 6: Commit** — `feat: matérialisation, validation et activation des lots`.

---

### Task 5: Suivi de l'ensemble actif par les instances

**Files:**
- Create: `versionnee/Suiveur.java`
- Test: `versionnee/SuiveurTest.java`

**Interfaces:**
- Consumes : `DepotVersions.ensembleActif()`, `Materialiseur`.
- Produces : `Suiveur(DepotVersions depot, Materialiseur m, Path racineLocale)` avec `void surChangement(Consumer<Path> appliquer)`, `void verifier()`, `Path courant()` (lève `IllegalStateException` tant qu'aucun ensemble n'est chargé), `Path amorcer(Duration attente, Runnable amorceDeLaCheffe)`.

Comportement : `verifier()` lit l'ensemble actif ; si son numéro diffère du numéro chargé, écrit `racineLocale/<numero>`, met à jour `courant()`, puis appelle `appliquer` (s'il est défini). Les répertoires plus anciens que le précédent sont supprimés. `amorcer` : si aucun ensemble n'existe, appelle `amorceDeLaCheffe` (qui scrute sans stabilité et active, voir Task 7) ; attend ensuite un ensemble actif jusqu'à `attente`, puis lève `IllegalStateException("aucune configuration active après …")` ; charge sans appeler `appliquer` et rend le répertoire.

- [ ] **Step 1: `SuiveurTest`** : `sansEnsembleActifRienNeSePasse` ; `unEnsembleNouveauEstMaterialiseEtApplique` (le répertoire passé au rappel contient les `.cfg`) ; `leMemeNumeroNeRappellePas` ; `unNumeroSuivantRappelleEtSupprimeLesPlusAnciens` ; `amorcerAppelleLAmorceQuandLaBaseEstVideEtRendLeRepertoire` ; `amorcerEchoueApresLAttenteSansEnsemble` (attente courte).
- [ ] **Step 2: Lancer, constater l'échec.** **Step 3: Implémenter `Suiveur`** (les attentes passent par un `LongConsumer` de pause injectable pour garder les tests rapides). **Step 4: Lancer, constater le succès.**
- [ ] **Step 5: Commit** — `feat: suivi de l'ensemble actif et rechargement local`.

---

### Task 6: Serveur HTTP

**Files:**
- Modify: `distant/Jeton.java` (rendre `empreinte(String)` publique)
- Create: `versionnee/{JetonsApplications,ServeurConfiguration}.java`
- Test: `versionnee/ServeurConfigurationTest.java`

**Interfaces:**
- Consumes : `DepotVersions`, `Jeton.empreinte`.
- Produces : `JetonsApplications.lire(Path fichier)` (une ligne `application;empreinte` de 64 hexadécimaux, `#` commente) et `boolean accepte(String application, String jeton)` (comparaison à temps constant).
- Produces : `ServeurConfiguration(DepotVersions depot, JetonsApplications jetons, LongSupplier horloge, Duration validiteAnnonce)` avec `void demarrer(InetSocketAddress adresse, SSLContext tls)` (`tls` nul : HTTP clair), `int port()`, `close()`.

Routes (JSON en entrée et en sortie, `Authorization: Bearer <jeton>`) :
- `POST /configuration/annonces`, corps `{"application":"web","activableLe":"2027-01-01T00:00:00+01:00"}` : 201 `{"annonce":<id>,"expireLe":<epoch>}` ; 400 si date invalide ou **passée** ; 401 sans jeton ou jeton inconnu ; 403 si le jeton n'est pas celui de cette application.
- `GET /configuration/applications/{application}/lots` : 200, liste des lots (id, origine, activation, statut, raison).
- `POST /configuration/lots/{id}/annuler` : 200 si le lot est PROGRAMME, 404 s'il n'existe pas, 409 sinon.
- `POST /configuration/applications/{application}/retour`, corps `{"lot":<id>,"activableLe":"..."}` (date facultative, défaut maintenant) : 201 avec le nouveau lot ; 404 lot inconnu ; 409 si le lot est d'une autre application ou n'a jamais été validé (REFUSE).
- Chaque appel est journalisé (application, route, code) sans le jeton.

- [ ] **Step 1: `ServeurConfigurationTest`** (`java.net.http.HttpClient`, port 0 sur `127.0.0.1`, `JetonsApplications` construit en mémoire) : `sansJetonRepond401` ; `unJetonDUneAutreApplicationRepond403AuLieuDeChangerLaBase` (Review Focus 5) ; `uneAnnonceValideRepond201EtEstEnBase` ; `uneDatePasseeRepond400` ; `listerLesLots` ; `annulerUnLotProgrammeEtRefuserUnDeuxiemeAppel` ; `unRetourEnArriereCreeUnLotDeRetour` ; `unRetourVersLeLotDUneAutreApplicationRepond409`.
- [ ] **Step 2: Lancer, constater l'échec.**
- [ ] **Step 3: Implémenter** avec `com.sun.net.httpserver.HttpServer` (et `HttpsServer` + `HttpsConfigurator` quand `tls` est fourni), un exécuteur à fils virtuels, `JsonMapper` pour les corps. Dates lues avec `OffsetDateTime.parse`.
- [ ] **Step 4: Lancer, constater le succès.**
- [ ] **Step 5: Commit** — `feat: endpoint HTTP d'annonce, d'annulation et de retour arrière`.

---

### Task 7: Câblage dans Guetteur

**Files:**
- Modify: `GuetteurProperties.java`, `ConfigurationGuetteur.java`, `application.properties`, `PartageDemarrageTest.java`
- Create: `ConfigurationVersionnee.java` (même paquet que `Verification`, qui est privée au paquet)
- Test: `VersionneeDemarrageTest.java` (même paquet)

**Interfaces:**
- Consumes : tout le paquet `versionnee`, `Verification.executer(Path, PrintStream, int, boolean)`, `Verrou`.
- Produces : propriétés `guetteur.versionnee.*` dans `GuetteurProperties.Versionnee(racine "", locale "${java.io.tmpdir}/guetteur-configuration", scrutation 1m, activation 5s, suivi 5s, annonce 1h, port 0, adresse 127.0.0.1, jetons "", magasin "", motDePasse "")` ajoutée comme dernier composant `versionnee` de `GuetteurProperties` (aucun appel direct de son constructeur dans le dépôt : tout passe par `Binder`).
- Produces : le bean `Suiveur` (présent seulement si `racine` n'est pas vide).

Câblage :
- `ConfigurationVersionnee` (`@Configuration`, `@ConditionalOnExpression("!'${guetteur.versionnee.racine:}'.isEmpty()")`) crée sa propre `Base` (nouvelle instance sur `guetteur.base.url`, répliquas 0 sur 1 : les tables sont communes) et refuse de démarrer, avec un message clair, si `guetteur.base.url` est vide, ou si `guetteur.partage.total` > 1 sans `guetteur.redis.url`. Elle fournit `DepotVersions`, `Materialiseur`, le fournisseur de cheffe (`Verrou` clé `guetteur:configuration:chef`, durée 15 s, `renouveler()` ; exception ou faux : pas cheffe ; sans Redis : toujours cheffe), `ValidateurEnsemble` (la fonction de vérification appelle `Verification.executer(chemin, sortie, partage.total, partage.dynamique)` et rend la sortie en raison si le code n'est pas 0), `Scrutateur`, `Activateur`, `Suiveur` (le bean `Suiveur` effectue l'amorçage à sa création : la cheffe scrute sans stabilité puis active, attente de 2 minutes pour les autres), et `ServeurConfiguration` (port 0 : non démarré ; adresse non locale sans magasin : démarrage refusé).
- Les trois tâches périodiques (`scrutation`, `activation`, `suivi`) sont lancées par un `ApplicationRunner`, après le démarrage, avec le même modèle que `repeter(...)` dans `ConfigurationGuetteur` (une exception est journalisée sans arrêter la répétition).
- `ConfigurationGuetteur` : `donnees(...)` reçoit un paramètre de plus `ObjectProvider<Suiveur> suiveur` (peut être `null` dans les tests existants) ; le répertoire de configuration devient `suiveur != null && suiveur.getIfAvailable() != null ? suiveur.getObject().courant() : Path.of(reglages.configuration())`, utilisé aux **quatre** endroits qui lisent aujourd'hui `reglages.configuration()` : `donnees`, le fournisseur du `Repartiteur`, `recharger`, et le test de configuration vide. `commandesExternes(...)` enregistre `suiveur.surChangement(chemin -> recharger(...))`. `recharger` prend le répertoire en paramètre.

- [ ] **Step 1: Mettre à jour les appelants existants** : dans `PartageDemarrageTest`, ajouter `null` comme quatrième argument des appels `donnees(reglages, null, null)`.
- [ ] **Step 2: Écrire `VersionneeDemarrageTest`** : `demarrerAvecUneRacineChargeLesHotesDuNAS` (racine en `@TempDir` avec un dossier d'application, `guetteur.base.url` = `jdbc:h2:mem:<nom>;MODE=PostgreSQL;DB_CLOSE_DELAY=-1`, contexte Spring Boot ou appel direct des méthodes de configuration comme dans `PartageDemarrageTest`) ; `sansBaseLeDemarrageEstRefuseAvecUnMessage` ; `sansRacineRienNeChange` (les tests existants le prouvent aussi).
- [ ] **Step 3: Lancer, constater l'échec.**
- [ ] **Step 4: Implémenter le câblage** décrit ci-dessus ; documenter chaque propriété dans `application.properties` dans le style des sections existantes.
- [ ] **Step 5: Lancer toute la suite** : `JAVA_HOME=... mvn -q test` ; attendu : tout passe (les tests qui demandent Redis ou un démon NRPE s'ignorent sans leurs propriétés).
- [ ] **Step 6: Commit** — `feat: câblage de la configuration versionnée`.

---

### Task 8: Essai de bout en bout, documentation et spec

**Files:**
- Test: `versionnee/BoutEnBoutTest.java`
- Create: `docs/configuration-versionnee.md`
- Modify: `CLAUDE.md`, `docs/superpowers/specs/2026-12-18-configuration-versionnee-design.md`

- [ ] **Step 1: Écrire `BoutEnBoutTest`** : une base partagée (`Base.memoire("nom", 0, 1)` deux fois), un NAS en `@TempDir`, deux `Suiveur` (deux répertoires locaux) et une seule cheffe, horloge réglable, `ValidationEnsemble` réelle (`ValidateurEnsemble` avec `ChargeurConfiguration`). Scénario : import initial (ensemble 1, les deux suiveurs chargent le même numéro) ; annonce pour J+1 jour, dépôt d'une nouvelle version, deux scans : lot PROGRAMME, ensemble inchangé ; horloge à J+1 : `activer()` écrit l'ensemble 2 et les deux suiveurs appellent le rappel avec le même numéro ; retour arrière vers le lot 1 : l'ensemble 3 reprend l'ancien contenu et un scan suivant ne recrée rien ; un lot invalide déposé : REFUSE, ensemble inchangé.
- [ ] **Step 2: Lancer, constater le succès** (`-Dtest=BoutEnBoutTest`), puis toute la suite.
- [ ] **Step 3: Écrire `docs/configuration-versionnee.md`** en prose : le principe, les propriétés, le déroulé d'une mise en production (annonce, dépôt, activation), le retour arrière, les routes HTTP avec un exemple `curl` pour chaque, le format du fichier des jetons, la mise en place du NAS en volume partagé monté en lecture seule, les limites connues : secrets en clair en base, messages de refus qui citent les lignes du fichier régénéré, une application ne se supprime pas par le NAS.
- [ ] **Step 4: `CLAUDE.md`** : ajouter une courte section « Configuration versionnée » qui renvoie à ce document et aux propriétés `guetteur.versionnee.*`.
- [ ] **Step 5: Reporter dans la spec** les quatre écarts de la section « Écarts avec la spec » ci-dessus (nouvelle table, statuts, origine, dates).
- [ ] **Step 6: Commit** — `docs: configuration versionnée (guide, CLAUDE.md, écarts de la spec)`.
