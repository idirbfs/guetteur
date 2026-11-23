# Moteur Redis, lot 11 : événements temps réel depuis le stream `evenements` (#225), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les indices `RUN_UPDATED` et `PRODUCTION_UPDATED` sont tirés du stream `app0000:evenements` (chaîne et environnement inclus, sans lecture SQL par événement), et plus rien n'est écrit dans ni lu depuis l'outbox `realtime_event`. Le contrat de trame (types, champs) est inchangé.

**Architecture :**
- Nouveau composant `RelaisFlux` (paquet `tempsreel`), qui n'existe qu'en `scheduler.moteur.mode=redis`. Chaque réplique lit TOUT le stream (pas de groupe de consommateurs : chaque réplique sert ses propres clients), par `MagasinExecutions.evenements(apres, n)` toutes les `scheduler.realtime.flux-ms`, et diffuse à ses sessions locales (`ConcentrateurSessions.diffuser`) et à ses abonnés internes (`Abonnes.notifier`, réveil de la remise des agents).
- Un événement du stream porte `production`, `run` (absent ou 0 = événement de production), `statut` et, facultatifs, `chaine` et `env` (que les scripts de fin du lot 5 écriront). S'ils manquent, `RelaisFlux` les résout par un cache borné : production → chaîne (lue dans le magasin), chaîne → environnement (`SourceConfiguration.contexte`, déjà en cache). Jamais de requête SQL par événement une fois le cache chaud.
- `RelaisOutbox` ne fait plus rien en mode redis (écriture, lecture, purge). Les indices qui ne viennent pas du stream (`CHAIN_UPDATED`, `AGENT_UPDATED`) passent entre répliques par le relais Pub/Sub existant (`scheduler.realtime.relais=redis`) ; sans lui ils restent locaux et un avertissement est journalisé au démarrage.
- Une réplique sans client ne lit pas le stream : elle suit seulement sa fin (une lecture d'un élément), pour qu'un premier client ne reçoive pas l'ancien.

**Pile :** Java 21, Spring, Lettuce (magasin des lots 1 à 4).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.7. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 11.

## Contraintes globales

- Mode par défaut `postgres` : rien ne change (aucun bean `RelaisFlux`, l'outbox garde son comportement).
- Contrat figé : aucun changement de nom de type ni de champ dans les trames.
- Jamais de donnée métier, de secret, d'URL ni de jeton dans un événement du stream ni dans un journal du canal.
- Tout réglage : champ dans `TempsReelProperties` + ligne commentée dans `application.properties`, même valeur (`ConfigurationParDefautTest`).
- Fichiers partagés touchés par ajouts minimaux : `Evenement`, `MagasinExecutions` (une méthode), `MagasinMemoire`, `MagasinRedis.evenements`.

## Décisions de conception

1. **Pas de groupe de consommateurs.** Chaque réplique doit voir chaque événement (ses clients sont locaux) : lecture simple depuis un curseur propre. Perte au redémarrage acceptée (indices : le client relit en REST à sa connexion).
2. **Événement de production.** `run` absent ou 0 dans le stream = `PRODUCTION_UPDATED` (`statut` = statut de la production, mêmes noms que `RunStatus`). À brancher par les scripts du lot 5 : `XADD ... 'production' P 'run' '0' 'statut' S 'chaine' C 'env' E`.
3. **Horodatage.** `ts` = partie ms de l'identifiant du stream s'il est plausible (≥ 2001), sinon l'horloge du service.
4. **Sans doublon.** En mode redis aucune transition d'état d'un run ne passe plus par un CAS SQL : le stream est l'unique source des `RUN_UPDATED`. Les appels explicites existants au publicateur restent actifs (idempotents côté client).
5. **Panne.** Une lecture en échec est comptée (`raison="flux"`) et journalisée sans détail ; le curseur ne bouge pas, la lecture reprend au cycle suivant.

## Points de vigilance pour la relecture

1. **Aucune écriture ni lecture de `realtime_event`** en mode redis.
2. **Aucun événement perdu ni doublé** entre deux lectures (curseur exclusif) ; un client connecté reçoit chaque événement une fois.
3. **ACL** : l'environnement résolu alimente le filtre d'accès comme avant ; chaîne introuvable = événement abandonné et compté, jamais diffusé sans contexte.
4. **Aucun secret** : seuls des identifiants et un statut sont lus.
5. **Mode postgres** strictement inchangé.

---

### Task 1: Port et magasins : contexte des événements et fin du flux

**Fichiers :** modifier `execution/Evenement.java`, `MagasinExecutions.java`, `memoire/MagasinMemoire.java`, `redis/MagasinRedis.java` ; tests `ContratMagasinExecutions` (+ sous-classes).

**Interfaces produites :**
- `Evenement(id, productionId, runId, statut, chaineId, environnement)` (`chaineId` 0 et `environnement` nul = absents) ; l'ancien constructeur à 4 arguments est conservé ; `runId` 0 = événement de production.
- `String finDuFlux()` : identifiant du dernier événement, `"0-0"` si le flux est vide.
- `MagasinMemoire.injecterEvenement(Evenement)` (tests) ; le magasin Redis lit les champs facultatifs `chaine`, `env`, et `run` absent = 0.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer : `finDuFluxVideEst00`, `finDuFluxSuitLeDernierEvenement`, `evenementsApresLaFinDuFluxEstVide`. Dans `MagasinRedisTest` : `evenementAvecContexteEtEvenementDeProductionSontLus` (XADD direct avec `chaine`, `env`, puis sans `run`).
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='MagasinMemoireTest'` → ÉCHEC (compilation).
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** mémoire, puis Redis d'essai → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): contexte des événements et fin du flux dans le magasin (#225)`.

### Task 2: Réglages du relais du flux

**Fichiers :** modifier `tempsreel/TempsReelProperties.java`, `application.properties` ; test `ConfigurationParDefautTest`.

- `scheduler.realtime.flux-ms=100` (période de lecture, minimum 20), `scheduler.realtime.flux-lot=500` (événements lus au plus par lecture).

- [ ] **Étape 1 :** ajouter la ligne du fichier seule, `ConfigurationParDefautTest` → ÉCHEC.
- [ ] **Étape 2 :** ajouter les champs, test → SUCCÈS.
- [ ] **Étape 3 :** commit `feat(temps-reel): réglages de lecture du flux d'événements (#225)`.

### Task 3: `RelaisFlux`

**Fichiers :** créer `tempsreel/RelaisFlux.java` ; modifier `TempsReelMetrics` (raison `flux`) ; test `tempsreel/RelaisFluxTest.java`.

**Comportement :** `cycle()` (public pour les tests, appelé par un fil `temps-reel-flux` démarré à `ApplicationReadyEvent`) : sans client (session ou client local) → curseur = `finDuFlux()` ; sinon lit `evenements(curseur, flux-lot)`, résout le contexte, construit `EvenementTempsReel.run/production(chaine, production, run, statut, env)` avec `ts`, diffuse localement et aux abonnés, avance le curseur, vide jusqu'à ce que le lot soit incomplet.

- [ ] **Étape 1 : tests**, qui doivent échouer (magasin mémoire, `ConcentrateurSessions` et sessions de capture, sans Spring) :
  - `unRunDuFluxEstDiffuseAvecSonContexte` (trame au contrat exact, ACL par environnement) ;
  - `unEvenementDeProductionEstDiffuse` ;
  - `contexteResoluParLaProductionQuandLEvenementNEnPortePas` (chaîne par le magasin, environnement par la source ; une seule résolution pour deux événements) ;
  - `chaineIntrouvableAbandonneEtCompte` ;
  - `sansClientLeCurseurSuitLaFinEtLePremierClientNeRecoitPasLAncien` ;
  - `chaqueEvenementEstDiffuseUneSeuleFois` (deux cycles) ;
  - `unLotPlusGrandQueLaLimiteEstVide` (1 200 événements, lot 500) ;
  - `uneErreurDuMagasinNeBougePasLeCurseur`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=RelaisFluxTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** test → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(temps-reel): relais du stream evenements vers les clients (#225)`.

### Task 4: Plus d'outbox en mode redis

**Fichiers :** modifier `tempsreel/RelaisOutbox.java`, `PlanificateurTempsReel.java` ; test `tempsreel/OutboxAbsenteEnModeRedisTest.java`.

- `RelaisOutbox` reçoit (facultatif) `SchedulerProperties` : en mode redis, `ecrire`, `initialiser`, `lire`, `purger` ne font rien (aucun accès à la table). `PlanificateurTempsReel` ne planifie plus sa lecture ni sa purge. Avertissement au démarrage si `relais` n'est pas `redis`.

- [ ] **Étape 1 : tests**, qui doivent échouer (contexte Spring `mode=redis`, `magasin=memoire`, `outbox-enabled=true`) : un `CHAIN_UPDATED` publié n'ajoute aucune ligne à `realtime_event` ; une ligne insérée à la main n'est jamais diffusée.
- [ ] **Étape 2 :** test → ÉCHEC.
- [ ] **Étape 3 :** implémenter.
- [ ] **Étape 4 :** test + `OutboxTempsReelTest` (mode postgres, inchangé) → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(temps-reel): plus d'outbox en mode redis (#225)`.

### Task 5: `EmissionTempsReelTest` et `FanOutTempsReelTest` en mode redis

**Fichiers :** créer `EmissionTempsReelRedisTest` (hérite de `EmissionTempsReelTest`, mode redis, magasin mémoire) et `FanOutTempsReelRedisTest` (deux répliques, Redis réel, `-Dtest.redis.url`).

- [ ] **Étape 1 :** `EmissionTempsReelRedisTest` : toutes les méthodes héritées + `unRunDuFluxArriveAuClientAuContrat` (événement injecté dans le magasin mémoire, trame exacte, ACL).
- [ ] **Étape 2 :** `FanOutTempsReelRedisTest` : `CHAIN_UPDATED` de A vers B par le relais Pub/Sub, un `XADD` dans le stream arrive une fois à chaque réplique (A et B), abonnement et ACL appliqués, aucune ligne dans `realtime_event`.
- [ ] **Étape 3 :** `mvn -q -o test -Dtest='EmissionTempsReelRedisTest'` puis, avec le Redis d'essai, `FanOutTempsReelRedisTest` → SUCCÈS.
- [ ] **Étape 4 :** commit `test(temps-reel): émission et fan-out rejoués en mode redis (#225)`.

### Task 6: Documentation

- [ ] Ajout court au paragraphe « moteur Redis » de `CLAUDE.md` ; section « à brancher après fusion » dans ce plan ; commit `docs(moteur): lot 11 dans CLAUDE.md (#225)`.

### À brancher après la fusion du lot 5

- Les scripts de fin ajoutent `'chaine' <id> 'env' <code>` à chaque `XADD` (évite toute résolution) et émettent un événement de production (`'run' '0'`, statut de la production) à chaque changement de statut de production, y compris la création.
- `RunStateService` et `OperatorService` en mode redis ne publient plus de `RUN_UPDATED` explicite (le stream suffit).
