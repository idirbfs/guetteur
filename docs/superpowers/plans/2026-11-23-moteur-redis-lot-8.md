# Moteur Redis, lot 8 : ressources MUTEX et QUOTA (#222), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, un run dont le job consomme des ressources (`MUTEX` capacité 1, `QUOTA` N) n'entre dans une file de prêts que s'il a obtenu **tous** ses jetons (tout ou rien). Sinon il reste `PENDING` avec le motif « en attente de la ressource X » et attend dans `attenteRessource:<id>`. Les jetons sont rendus à la fin du run et au retry ; une réservation `PENDING` abandonnée expire (TTL de la ressource). La priorité (score des files) est inchangée.

**Architecture :**
- Réservation en **deux scripts avec compensation** (les clés de ressource n'ont pas le hash tag de la production) : script 1 `reserver-ressources.lua` (jetons), script 2 `preparer-reserve.lua` (transition `WAITING`/en attente → `PENDING` + file). Si le script 2 est perdu (run arrêté entre-temps), compensation `liberer-ressources.lua`.
- `app0000:ressource:<id>` (hash) : champ `u` = quantité utilisée, un champ `<production>:<run>` = `quantité|acquisMs|ttlMs` par détenteur. Le run porte `ressources` (`id:qté,id:qté`) et `avecRessources=1` ; en attente : `attenteRessource` (id de la ressource bloquante, `0` = à réserver après un retry). `app0000:attenteRessource:<id>` (zset, score = rang de file du run), `app0000:aReserver` (zset : retries échus de runs à ressources), `app0000:ressourcesLiberees` (ensemble : ressources dont des jetons ont été rendus), `app0000:ressourcesActives` (ensemble : ressources à balayer).
- La capacité, la quantité et le TTL viennent de postgres (`SourceConfiguration.ressources(jobId)`, cache 30 s comme la priorité) et sont passés au script : aucune configuration dans Redis, aucun secret.
- Libération : dans les méthodes du magasin `terminer` et `planifierRetry` (juste après le script de fin), plus un **balayage** (`balayer-ressource.lua`, au plus toutes les 5 s) qui rend les jetons d'un run terminal, absent, ou `PENDING` en retry, et ceux d'une réservation `PENDING` non prise plus vieille que le TTL (le run repart alors en attente). Un run `RUNNING` ne perd jamais son jeton. La fenêtre entre le script de fin et la libération (crash) est rattrapée par le balayage.
- Éveil : `MoteurRedis.cycle()` traite d'abord les retries à réserver, puis, pour chaque ressource libérée, ses attentes dans l'ordre de score (priorité, puis ancienneté) ; une attente qui ne passe pas reste en place.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 5).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.3 et §5.6. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 8.

## Contraintes globales

- Mode `postgres` inchangé (`RessourceService` et ses tests intacts) ; aucun bean nouveau hors mode redis.
- Aucune clé ne contient de secret ni de payload ; seuls des identifiants et des quantités.
- Aucune nouvelle propriété (le TTL est celui de la ressource ; la période du balayage est une constante).
- Fichiers partagés touchés de façon localisée : `MagasinExecutions` (bloc ajouté en fin), `MagasinMemoire` et `MagasinRedis` (blocs ajoutés + 3 lignes de crochets), `relancer.lua` (une branche), `SourceConfiguration`/`SourceConfigurationPostgres`, `MoteurRedis`, `CLAUDE.md`.

## Décisions de conception

1. **Où se réserve-t-on ?** À l'évaluation (`WAITING → PENDING`), avant la mise en file : un run en file détient donc toujours ses jetons et la prise reste inchangée. Le run en attente de ressource est `PENDING` sans file, comme aujourd'hui.
2. **Priorité.** Le score de file (`(1000 − priorité) × 10¹² + ms`) est calculé comme avant, mémorisé (`scorePret`) et sert aussi de score dans `attenteRessource` : à la libération, le plus prioritaire (puis le plus ancien) passe en premier.
3. **Tout ou rien.** Le script 1 vérifie toutes les ressources avant d'en prendre une ; refus : rien n'est pris, il renvoie la première ressource qui manque (ordre des id) et son occupation, pour le motif.
4. **Idempotence.** Un run qui détient déjà ses jetons réussit sans rien reprendre.
5. **Éligibilité.** Le script 1 refuse (`NON_ELIGIBLE`) un run qui n'est ni `WAITING` ni en attente de ressource : jamais de jeton pour un run mort.
6. **Retry.** Les jetons sont rendus au retry (comme `RessourceService.liberer`) ; `relancer.lua` envoie un run `avecRessources` dans `aReserver` (motif, `attenteRessource=0`) au lieu de la file ; le moteur le réserve au cycle suivant.
7. **Hors périmètre.** `AGENT` (lot 13 : il garde son motif « agent »), opérateurs (lot 12 : ils passent par `transition`, le balayage rend les jetons), métriques d'attente (lot 10).

## Points de vigilance pour la relecture

1. Jamais plus de capacité délivrée, même avec deux moteurs concurrents (scripts atomiques).
2. Tout ou rien : aucun jeton laissé sur une ressource libre quand une autre manque.
3. Aucun jeton orphelin après : fin, retry, abandon opérateur, TTL, run supprimé.
4. Un run `RUNNING` ne perd jamais son jeton ; une réservation `PENDING` périmée n'est jamais lancée sans jeton.
5. Compensation : transition perdue entre les deux scripts = jetons rendus.
6. Priorité et file de prêts inchangées pour les jobs sans ressource.

---

### Task 1: Magasin : réservation tout ou rien, libération, compensation

**Fichiers :** `execution/MagasinExecutions.java`, `memoire/MagasinMemoire.java`, `redis/MagasinRedis.java` ; créer `execution/BesoinRessource.java`, `execution/ResultatReservation.java`, `redis/reserver-ressources.lua`, `redis/liberer-ressources.lua` ; tests `ContratMagasinExecutions`.

**Interfaces produites :**
- `record BesoinRessource(long ressourceId, String nom, int quantite, int capacite, long ttlSecondes)`.
- `record ResultatReservation(Etat etat, long ressourceId, int utilise, int capacite)`, `enum Etat { RESERVEE, REFUSEE, NON_ELIGIBLE }`.
- `ResultatReservation reserverRessources(long productionId, long runId, List<BesoinRessource> besoins, Instant maintenant)` ;
- `int libererRessources(long productionId, long runId)` ; `int ressourceUtilisee(long ressourceId)` (lecture).

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer : `mutexUnSeulALaFois`, `quotaRespecte`, `reservationToutOuRien` (rien pris sur la ressource libre), `reservationIdempotente`, `reservationRefuseUnRunNonEligible`, `libererRendLesJetonsEtSignaleLaRessource`.
- [ ] **Étape 2 :** `mvn -q -o test -Dsurefire.forkCount=1 -Dtest=MagasinMemoireTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter les deux magasins et les scripts.
- [ ] **Étape 4 :** mémoire, puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): réservation tout ou rien des ressources et libération (#222)`.

### Task 2: Magasin : attente, transition réservée, compensation, crochets de fin et de retry

**Fichiers :** mêmes magasins ; créer `redis/preparer-reserve.lua`, `redis/attendre-ressource.lua` ; modifier `redis/relancer.lua` ; tests du contrat.

**Interfaces produites :**
- `boolean mettreEnAttente(long productionId, long runId, long ressourceId, Long score, String motif)` : `WAITING` ou attente → `PENDING` + motif + `attenteRessource:<id>` ; faux si le run est ailleurs.
- `boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant)` : script 2 ; le run doit détenir ses jetons ; sort des attentes, entre dans sa file ; `score` nul = rang mémorisé.
- `List<RefRun> enAttente(long ressourceId, int n)`, `void retirerAttente(long ressourceId, RefRun)`, `List<RefRun> aReserver(int n)` (retrait), `List<Long> ressourcesLiberees(int n)` (retrait), `record RefRun(long productionId, long runId)`.
- Crochets : `terminer` et `planifierRetry` rendent les jetons ; `relancerRetries` envoie un run `avecRessources` dans `aReserver`.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer : `compensationSiTransitionPerdue`, `mettreEnAttenteInscritLeRunParScore`, `preparerReserveSortDeLAttenteEtEntreEnFile`, `preparerReserveSansJetonsRefuse`, `terminerLibereLesJetons`, `retryLibereEtRenvoieVersLaReservation`, `ressourcesLibereesSontRetirees`.
- [ ] **Étape 2 :** `MagasinMemoireTest` → ÉCHEC. **Étape 3 :** implémenter. **Étape 4 :** mémoire puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): attente des ressources, transition réservée et crochets de fin et de retry (#222)`.

### Task 3: Magasin : balayage et TTL des réservations

**Fichiers :** mêmes magasins ; créer `redis/balayer-ressource.lua` ; tests du contrat.

**Interface produite :** `int balayerRessources(Instant maintenant)` : nombre de runs dont les jetons ont été rendus.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer : `ttlLibereUneReservationAbandonnee` (le run repart en attente, plus en file), `ttlNeLiberePasUnRunEnCours`, `ttlNeLiberePasUneReservationRecente`, `balayageLibereUnRunTerminalSansCrochet`, `balayageLibereUnRunAbandonneParTransition`.
- [ ] **Étapes 2 à 4** comme ci-dessus. **Étape 5 :** commit `feat(moteur): balayage et TTL des réservations de ressources (#222)`.

### Task 4: Configuration et moteur

**Fichiers :** `moteur/SourceConfiguration.java`, `SourceConfigurationPostgres.java`, `MoteurRedis.java` ; tests `SourceConfigurationTest`, `MoteurRedisTest` (cas « lot 8 » remplacé), nouveau `MoteurRedisRessourcesTest`.

**Interfaces produites :** `List<BesoinRessource> ressources(long jobId)` (par ressource croissante ; `aDesRessources` conservée) ; `MoteurRedis` : réservation à l'évaluation, éveil des attentes, retries à réserver, balayage (5 s).

- [ ] **Étape 1 : tests**, qui doivent échouer (magasin mémoire, exécuteur de test) : `mutexUnSeulALaFoisPuisLeSuivant`, `quotaAdmetNRunsEtLeSuivantAttend`, `toutOuRienLeMoteurNePrendRienSurLaRessourceLibre`, `motifDAttenteDecritLaRessource`, `libereALaFinPeuImporteLeStatut` (DONE_OK, DONE_KO), `retryRelibereEtReserveDeNouveau`, `laPrioriteDepartageLesAttentes`, `aPrioriteEgaleLAnciennetePrime`, `runArreteEntreLesDeuxScriptsRendLesJetons` (compensation côté moteur), `ttlLibereUneReservationPerimeeMaisJamaisUnRunEnCours`, `sansRessourceLeMoteurNeChangePas` ; `SourceConfigurationTest#ressourcesDuJob`.
- [ ] **Étape 2 :** `mvn -q -o test -Dsurefire.forkCount=1 -Dtest='MoteurRedisRessourcesTest,SourceConfigurationTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter. **Étape 4 :** + `MoteurRedisTest`, `MoteurRedisFinsTest`, `GardeRedisTest`, `ConfigurationParDefautTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): ressources MUTEX et QUOTA dans le moteur redis (#222)`.

### Task 5: Vérifications finales

- [ ] Redis d'essai : `MagasinRedisTest` complet (`-Dtest.redis.url=redis://127.0.0.1:16386/9`), arrêt du `port-forward`.
- [ ] `mvn test -Dsurefire.forkCount=1` complet ; échecs connus rejoués seuls.
- [ ] Relecture indépendante (`code-review`, niveau high), corrections, retest.
- [ ] Ajout court au paragraphe moteur Redis de `CLAUDE.md` ; commit `docs(moteur): lot 8 dans CLAUDE.md (#222)`.

## Reste explicitement hors du lot

Agents (lot 13), actions opérateur sur les runs en attente (lot 12), jauges d'attente et d'occupation par ressource en mode redis (lot 10), reprise après coupure Redis (lot 14).
