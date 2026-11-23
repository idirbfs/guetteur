# Moteur Redis, lot 9 : archive des productions terminées (#223), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, une production terminée est copiée dans postgres (`production`, `run`) en un `INSERT` final par run, ses cumuls `run_stat_*` sont alimentés depuis les mêmes données, puis ses clés Redis sont supprimées. Un retard d'archivage ne bloque pas le moteur : la production reste lisible dans Redis tant qu'elle n'est pas archivée.

**Architecture :**
- Flux `app0000:archive` (un champ `production = <id>`), groupe `archiveur`. Le script de clôture du lot 5 y ajoute la production ; le lot 9 fournit `MagasinExecutions.demanderArchivage` (même effet, pour les tests et pour le lot 5) et n'en dépend pas.
- Le magasin gagne : `demanderArchivage`, `aArchiver` (nouvelles demandes du groupe, puis demandes livrées à un consommateur muet depuis plus de `archive-reclamation-s` : `XAUTOCLAIM`), `lireArchivable`, `purger` (suppression des clés, expiration de `unique`/`derniere`), `acquitterArchivage` (`XACK` + `XDEL`), `archivesEnAttente` (`XLEN`), `productionsDeLaChaine` et `supprimerProductionsDeLaChaine` (suppression d'une application). Une nouvelle classe `ArchiveRedis` porte le code Redis (le fichier `MagasinRedis` ne reçoit que des délégations d'une ligne).
- `Archiveur` (paquet `execution.archive`, bean du mode redis, fil actif seulement si `scheduler.enabled`, sur **chaque** réplique, sans lease : le groupe de consommateurs répartit le travail) : `cycle()` lit au plus `archive-lot` demandes, archive en une transaction (repli : une transaction par production), purge, acquitte.
- `EcritureArchive` : `INSERT ... ON CONFLICT DO NOTHING` de la production (un 0 = déjà archivée : ni runs ni cumuls), puis des runs par lot JDBC, puis les cumuls, **dans la même transaction** : un cumul n'est jamais compté deux fois.
- Cumuls : `CumulRuns.cumulerArchive(lignes)` réutilise l'agrégation et l'écriture de `CumulRuns` (une seule source des règles de cumul). En mode redis, `CumulRuns.passer()` ne parcourt plus la table `run` (sinon doublon avec l'archive) mais garde la purge de rétention des cumuls.

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.1, §5.9, §5.5 (unicité). Feuille de route : lot 9.

## Contraintes globales

- Mode `postgres` inchangé : aucun bean `execution.archive` n'existe, `CumulRuns` garde son comportement, `ChainController` ne consulte rien de plus (`@Autowired(required = false)`).
- Aucun secret ni `taskPayload` dans Redis ni dans l'archive ajoutée : l'archive ne copie que les champs de la liste ci-dessous.
- Toute nouvelle propriété : champ dans `SchedulerProperties.Moteur` + ligne commentée dans `application.properties`, même valeur (`ConfigurationParDefautTest`).
- Fichiers partagés touchés par ajouts localisés seulement : `MagasinExecutions`, `MagasinRedis`, `MagasinMemoire`, `SchedulerProperties`, `application.properties`, `CLAUDE.md`. Nouveaux : `ArchiveRedis`, `purger-archivee.lua`, `execution/archive/*`.
- Français dans le code, les commentaires et les messages.

## Contrat de lecture de l'archive (ce que le lot 5 doit écrire)

`lireArchivable` rend `EtatProduction` + `EtatRun` (champs déjà connus) et deux dictionnaires bruts de champs supplémentaires, lus s'ils existent (instants en ISO-8601, jamais d'erreur si absents) :
- production : `debut`, `fin`, `enErreur` (`1`/`0`), `messageErreur`, `parentRun` ; à défaut `started_at` = plus petit début de run, `ended_at` = plus grande fin de run ;
- run : `finEnregistree`, `retardMs`, `sortie` (référence, jamais le contenu), `lancementId`, `agent`, `remisLe`, `recuLe`, `force`, `prochainEssai` ; à défaut `fin_enregistree_le` = `fin`.

## Décisions de conception

1. **Unité d'archivage = la production.** Production nouvelle : `INSERT` de la production, des runs, des cumuls. Production déjà présente (`ON CONFLICT DO NOTHING` renvoie 0 et l'id existe) : rien n'est écrit (idempotence et rejeu après crash entre commit et purge). Une demande dont la production n'est plus terminale (reprise par un opérateur avant l'archivage) ou n'existe plus est simplement acquittée : jamais l'état actif ET archivé (A4).
2. **Clés `unique` et `derniere`.** Elles ne sont pas supprimées à l'archivage mais **expirent** après `archive-garde-s` (48 h) : `unique:<chaîne>:<date>:<occ>` (garde d'idempotence encore active pendant la fenêtre où un rejeu peut arriver ; ensuite l'archive postgres et sa contrainte unique prennent le relais, `RegistreProductionsRedis.existe/derniere` y repliant déjà) ; `derniere:<chaîne>:<date>` seulement si elle vaut l'occurrence archivée (une occurrence plus récente encore active la garde). Une nouvelle création l'écrase par `SET` et lève l'expiration.
3. **Cumuls.** Les fins comptent les runs terminaux (comme `CumulRuns` : `RunStatus.TERMINAUX`), les démarrages les runs ayant un début (statut pseudo `DEMARRE`). `CumulRuns` ne lit plus `run` en mode redis (doublon) ; l'archive est la seule source des cumuls en mode redis.
4. **Clés étrangères.** Chaîne disparue (suppression de l'application) : la production est purgée sans archive. Agent, étape ou parent absents : repli une fois avec ces références à `NULL`. Autre échec : la demande reste en attente (rejouée après `archive-reclamation-s`), métrique `scheduler_archive_echecs_total`. Limite connue : `parent_run_id` d'une fille de sous-chaîne archivée avant le run parent est écrit à `NULL` (lot 7 à reprendre).
5. **Suppression d'une application.** `ChainController.supprimerLHistorique` ajoute les productions du magasin (actives, ou terminées non archivées) aux comptes du 409 et aux suppressions ; une production non anticipée non terminale bloque comme en postgres ; la purge Redis part après le commit de la transaction. Index `app0000:chaine:<id>:productions` (écrit avant la création, retiré en cas de rejeu) pour les retrouver sans balayage.
6. **Réactivation (lot 12).** Une production réactivée sera réarchivée : le lot 12 devra remplacer la ligne (l'`ON CONFLICT DO NOTHING` du lot 9 ne l'écrase pas) ; non traité ici.

## Points de vigilance pour la relecture

1. **Idempotence** : deux archiveurs sur la même production, ou une demande rejouée, ne produisent ni doublon de ligne ni double cumul.
2. **Cumuls identiques** à ceux du mode postgres pour les mêmes runs.
3. **Aucune clé de production restante** après archivage ; `unique`/`derniere` expirent ; une `derniere` d'une occurrence plus récente n'expire pas.
4. **Production réouverte avant l'archivage** : ni insertion ni purge.
5. **Suppression d'application** : productions Redis comptées, 409 sans `historique`, purge avec, rien de purgé si la transaction échoue.
6. Aucun secret ni payload dans les champs copiés.

---

### Task 1 : Magasin : flux d'archive, lecture archivable, purge, index par chaîne

**Fichiers :**
- Modifier : `execution/MagasinExecutions.java` (méthodes ci-dessus), `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java` (délégations + index par chaîne à la création).
- Créer : `execution/DemandeArchivage.java`, `execution/ProductionArchivable.java` (records, avec `RunArchivable`), `execution/redis/ArchiveRedis.java`, `src/main/resources/redis/purger-archivee.lua`.
- Tests : `execution/ContratMagasinExecutions.java` (+ les deux sous-classes).

- [ ] **Étape 1 : écrire les tests de contrat**, qui doivent échouer (méthodes absentes) :
  - `demandeArchivageLueUneSeuleFoisParConsommateur` ;
  - `demandeNonAcquitteeRedevientLisibleApresReclamation` ;
  - `acquitterRetireLaDemande` (`archivesEnAttente` = 0) ;
  - `lireArchivableRendRunsEtChamps` ;
  - `purgerSupprimeToutesLesClesEtFaitExpirerUniqueEtDerniere` (la production disparaît, la chaîne n'est plus active, `idProduction` reste lisible pendant la garde) ;
  - `purgerRefuseUneProductionNonTerminale` ;
  - `derniereDUneOccurrencePlusRecenteNExpirePas` ;
  - `productionsDeLaChaineEtSuppressionTotale`.
- [ ] **Étape 2 :** `mvn test -Dtest=MagasinMemoireTest` → ÉCHEC (compilation).
- [ ] **Étape 3 : `MagasinMemoire`** (flux avec livraisons et acquittements, extras de test, purge, index par chaîne).
- [ ] **Étape 4 :** `mvn test -Dtest=MagasinMemoireTest` → SUCCÈS.
- [ ] **Étape 5 : `ArchiveRedis` + `purger-archivee.lua`** (`XGROUP CREATE ... MKSTREAM`, `XREADGROUP`, `XAUTOCLAIM`, `XACK`/`XDEL`, `XLEN`).
- [ ] **Étape 6 :** `mvn test -Dtest=MagasinRedisTest -Dtest.redis.url=redis://127.0.0.1:16381/14` → SUCCÈS.
- [ ] **Étape 7 :** commit `feat(moteur): flux d'archive, lecture archivable et purge dans le magasin (#223)`.

### Task 2 : Écriture de l'archive dans postgres et cumuls

**Fichiers :**
- Créer : `execution/archive/EcritureArchive.java`.
- Modifier : `runs/CumulRuns.java` (`cumulerArchive`, `LigneStat`, aucun parcours de `run` en mode redis).
- Tests : `execution/archive/ArchiveEcritureTest.java` (`@SpringBootTest`, H2, mode postgres : `EcritureArchive` construit à la main avec le `JdbcTemplate`, le gestionnaire de transactions et `CumulRuns` du contexte).

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `productionArchiveeLisibleDansPostgres` : relue par `ProductionRepository` et `RunRepository` (statuts, tentatives, instants, code, sortie) ;
  - `archivageIdempotent` : deux archivages = une ligne par production et par run, cumuls inchangés ;
  - `cumulsIdentiquesAuModePostgres` : mêmes runs écrits à la main dans `run` puis cumulés par `CumulRuns.passer()` = mêmes lignes `run_stat_*` que l'archive ;
  - `chaineDisparueEstSignalee` ;
  - `referencesAbsentesRepliEnNull` (agent inconnu).
- [ ] **Étape 2 :** `mvn test -Dtest=ArchiveEcritureTest` → ÉCHEC.
- [ ] **Étape 3 : implémentation** ; vérifier que `ON CONFLICT DO NOTHING` passe sur H2 `MODE=PostgreSQL`.
- [ ] **Étape 4 :** `mvn test -Dtest=ArchiveEcritureTest,CumulRunsTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): écriture de l'archive et cumuls dans la même transaction (#223)`.

### Task 3 : `Archiveur`, propriétés, boucle, métriques

**Fichiers :**
- Créer : `execution/archive/Archiveur.java`, `execution/archive/BoucleArchive.java`.
- Modifier : `scheduler/SchedulerProperties.java` (`archiveMs` 1000, `archiveReclamationS` 60, `archiveGardeS` 172800), `application.properties`.
- Tests : `execution/archive/ArchiveurTest.java` (`@SpringBootTest` redis + mémoire), `ConfigurationParDefautTest`.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `productionTermineeArchiveeEtPurgee` (demande, `cycle()`, ligne postgres, clés absentes, cumuls) ;
  - `rejeuApresCrashEntreCommitEtPurgeSansDoublon` ;
  - `productionReouverteAvantArchivageNEstNiArchiveeNiPurgee` ;
  - `deuxArchiveursNeDoublentRien` (2 fils, même flux) ;
  - `demandeSansProductionEstAcquittee` ;
  - `echecDUneProductionNeBloquePasLesAutres` ;
  - `metriquesArchive`.
- [ ] **Étape 2 :** `mvn test -Dtest=ArchiveurTest` → ÉCHEC.
- [ ] **Étape 3 : implémentation** ; propriétés ; boucle (`scheduler.enabled`).
- [ ] **Étape 4 :** `mvn test -Dtest=ArchiveurTest,ConfigurationParDefautTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): archiveur de productions terminées sur chaque réplique (#223)`.

### Task 4 : Suppression d'une application et productions du magasin

**Fichiers :**
- Créer : `execution/archive/HistoriqueRedis.java`.
- Modifier : `web/ChainController.java` (champ facultatif, `supprimerLHistorique`).
- Tests : `execution/archive/SuppressionApplicationRedisTest.java`.

- [ ] **Étape 1 : tests**, qui doivent échouer :
  - `suppressionSansHistoriqueRefuseeSiProductionDansRedis` (409, message avec les comptes) ;
  - `suppressionAvecHistoriqueVideRedisEtPostgres` ;
  - `productionActiveDansRedisBloque` ;
  - `anticipeeDansRedisNeBloquePas` ;
  - `echecDeLaTransactionNePurgeRien`.
- [ ] **Étape 2 :** `mvn test -Dtest=SuppressionApplicationRedisTest` → ÉCHEC.
- [ ] **Étape 3 : implémentation** (purge Redis après commit).
- [ ] **Étape 4 :** `mvn test -Dtest=SuppressionApplicationRedisTest,ChainDeletionTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): la suppression d'une application voit les productions du magasin (#223)`.

### Task 5 : Documentation, suite complète, relecture

- [ ] Ajouter au paragraphe moteur Redis de `CLAUDE.md` un court alinéa « lot 9 ».
- [ ] `mvn test` complet, plus `MagasinRedisTest` sur Redis réel.
- [ ] Relecture indépendante (code-review, niveau high), corrections, nouveau test.
- [ ] Commit `docs(moteur): lot 9 dans CLAUDE.md (#223)`.

## À brancher après fusion

- Lot 5 : le script de clôture d'une production ajoute `XADD app0000:archive * production <id>` (ou appelle `demanderArchivage`) et écrit les champs du contrat de lecture ci-dessus.
- Lot 7 : `parent_run_id` d'une fille archivée avant son run parent (écrit à `NULL` pour l'instant).
- Lot 10 : `CumulRuns` ne lit plus `run` en mode redis ; les lectures fusionnent Redis et postgres.
- Lot 12 : réarchivage d'une production réactivée (remplacement de la ligne).
