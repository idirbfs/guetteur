# Moteur Redis, lot 3 : création des productions dans Redis (#217), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les déclencheurs (CRON, CYCLIC, manuel, webhook) et les liens entre applications créent leurs productions et leurs runs dans le magasin Redis, plus dans postgres.

**Architecture :**
- La création passe par une interface `RegistreProductions`, avec deux implémentations choisies par `scheduler.moteur.mode` :
  - `RegistreProductionsPostgres` : le code actuel, déplacé sans changement de comportement ;
  - `RegistreProductionsRedis` : `MagasinExecutions` et `BlocsIdentifiants`, avec repli sur postgres pour les productions créées avant la bascule.
- `TriggerScheduler` garde ses règles (idempotence, cycles, anticipation, sauts prévus, cascade des liens, verrou de la chaîne dans postgres). Il délègue les lectures et l'écriture au registre.

**Pile :** Java 21, Spring, Lettuce et Lua (lot 1), JDBC (lot 2).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.5. Feuille de route : `docs/superpowers/plans/2026-11-23-moteur-redis.md`, lot 3.

## Contraintes globales

- Mode par défaut `postgres`, en production et en test. Les tests existants ne changent pas de mode.
- Topologie Redis répliquée (Sentinel), pas Cluster. Un script peut toucher les clés globales.
- Aucune clé Redis ne contient de secret ni de `taskPayload`.
- Toute nouvelle propriété a un champ dans `SchedulerProperties.Moteur` et une ligne commentée dans `application.properties`, avec la même valeur par défaut.
- Ids de production et de run en mode `redis` : `BlocsIdentifiants.prochaineProduction()` et `prochainRun()` (≥ 10¹²).
- Le verrou de la chaîne (`ChainRepository.lockById`), pris avant toute lecture, reste dans postgres : c'est la configuration.
- Français dans le code, les commentaires et les messages.

## Points de vigilance pour la relecture

1. **Bascule d'un CRON.** Une production a été créée par le moteur postgres pour (chaîne, date), puis le mode passe à `redis`. Un nouveau passage ne doit pas la recréer : repli sur `productionRepository`.
2. **Cyclique dont la production précédente est active dans Redis** : le créneau est sauté, et la métrique `cycleSaute` est comptée pour un créneau passé.
3. **Délai de commande Redis dépassé pendant la création** : le rejeu doit retrouver l'id existant, pas créer un doublon ni conclure « déjà fait » à tort.
4. **Création anticipée** (créneau futur) : `prevueLe` est posé, comme `scheduledAt` aujourd'hui.

---

### Task 1: Extensions du magasin pour la création

**Fichiers :**
- Modifier :
  - `execution/MagasinExecutions.java`, `execution/EtatRun.java` ;
  - `execution/memoire/MagasinMemoire.java`, `execution/redis/MagasinRedis.java` ;
  - `src/main/resources/redis/creer-production.lua` ;
  - `scheduler/SchedulerProperties.java` (`Moteur`), `application.properties`.
- Tests : `execution/ContratMagasinExecutions.java` et les deux sous-classes.

**Interfaces produites :**
- `long creerProduction(EtatProduction production, List<EtatRun> runs)`. Elle **remplace** la version `boolean`. Elle renvoie `production.id()` si la production est créée, sinon l'id de la production existante pour (chaîne, date, occurrence), lu dans la valeur de la clé d'unicité. Un rejeu après un délai dépassé est donc sans ambiguïté.
- `OptionalInt derniereOccurrence(long chaineId, LocalDate date)` : clé `app0000:derniere:<chaine>:<date>`, mise au maximum par le script de création.
- `boolean chaineActive(long chaineId)` : ensemble `app0000:chaine:<id>:actives`. La création ajoute la production ; la clôture (lot 5) la retirera.
- `EtatRun` reçoit deux composantes, en fin de record : `boolean sauteParOperateur, String details`. Elles sont écrites seulement à la création. Un run peut naître `SKIPPED` (saut prévu). `details` vaut au plus 500 caractères et ne contient pas de secret.
- Propriété `scheduler.moteur.magasin=redis`, avec deux valeurs :
  - `redis` : `MagasinRedis`, conditionné par `mode=redis` **et** `magasin=redis` ;
  - `memoire` : `MagasinMemoire` en bean, conditionné par `mode=redis` et `magasin=memoire`. Usage réservé aux tests, à écrire dans le commentaire de la propriété.

- [ ] **Étape 1 : tests du contrat**, qui doivent échouer :
  - `creationRenvoieLIdCree` ;
  - `secondeCreationRenvoieLIdExistant` : même (chaîne, date, occurrence) avec un autre id proposé → l'id de la première ;
  - `derniereOccurrenceSuitLeMaximum` : création des occurrences 0 puis 2 → `OptionalInt.of(2)`, et vide pour une autre date ;
  - `chaineActiveApresCreation` ;
  - `runNeSauteParOperateurConserve` : `SKIPPED`, `sauteParOperateur=true` et `details` relus à l'identique.
  - dans `BlocsIdentifiantsTest` (reporté du lot 2) : `tailleDeBlocEgaleALIncrementDesSequences`, qui lit l'incrément de `run_id_bloc` et `production_id_bloc` dans `information_schema.sequences` et vérifie qu'il est égal à `BlocsIdentifiants.TAILLE_BLOC` ; puis renforcer `nouveauBlocALaFrontiere` : la 10 000e valeur vaut `premier + 9999`.

  Adapter les tests existants qui utilisaient le retour `boolean`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest='MagasinMemoireTest'` → ÉCHEC.
- [ ] **Étape 3 :** implémenter dans les deux magasins. Le script de création écrit `derniere`, `chaine:<id>:actives`, `sauteParOperateur` et `details`, et renvoie l'id existant si la clé d'unicité est prise.
- [ ] **Étape 4 :** lancer `MagasinMemoireTest`, puis `MagasinRedisTest` contre le Redis d'essai (`kubectl port-forward -n app0000 pod/redis-essai 16380:6379 &` puis `-Dtest.redis.url=redis://127.0.0.1:16380/15`), puis `ConfigurationParDefautTest` → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): magasin, création idempotente, dernière occurrence, chaînes actives (#217)`.

### Task 2: `RegistreProductions`, implémentation postgres sans changement de comportement

**Fichiers :**
- Créer :
  - `scheduler/creation/RegistreProductions.java` ;
  - `scheduler/creation/RegistreProductionsPostgres.java`.
- Modifier : `scheduler/TriggerScheduler.java`.

**Interfaces produites :**

```java
public interface RegistreProductions {
    /** Plus grande occurrence existante pour (chaîne, date), vide s'il n'y en a pas. */
    OptionalInt derniereOccurrence(long chaineId, LocalDate date);
    /** Vrai si la chaîne a une production PENDING ou RUNNING. */
    boolean chaineActive(long chaineId);
    /** Vrai si la production (chaîne, date, occurrence) existe déjà. */
    boolean existe(long chaineId, LocalDate date, int occurrence);
    /** Crée la production et ses runs (une par étape active, sauts prévus consommés si occurrence 0) ; renvoie la production créée ou existante. */
    Production creer(Chain chaine, LocalDate date, int occurrence, Instant creneau, Instant maintenant);
}
```

`creer` renvoie une entité `Production`, comme aujourd'hui, car `fireNow` et `creerPourWebhook` la renvoient à leurs appelants. En mode `redis`, c'est une instance non persistée, avec `id`, `chain`, `dateProduction`, `occurrence`, `status` et `scheduledAt`.

- [ ] **Étape 1 :** déplacer dans `RegistreProductionsPostgres` :
  - le corps de `creerProduction` (ligne ~536 de `TriggerScheduler`), y compris les sauts prévus, la métrique d'anticipation, le journal et l'événement temps réel ;
  - les trois lectures de `productionRepository` utilisées par `createProductionIfAbsent` et `creerProductionsDesSuccesseurs`.

  `TriggerScheduler` appelle désormais `registre.*`. Bean conditionnel `mode=postgres` (`matchIfMissing=true`).
- [ ] **Étape 2 :** `mvn -q -o test`, suite complète → SUCCÈS, sans modifier aucun test existant (refactorisation pure).
- [ ] **Étape 3 :** commit `refactor(moteur): création des productions derrière RegistreProductions (#217)`.

### Task 3: `RegistreProductionsRedis` et création en mode redis

**Fichiers :**
- Créer :
  - `scheduler/creation/RegistreProductionsRedis.java` ;
  - le test `src/test/java/com/homelab/app/creation/CreationRedisTest.java`.

**Interfaces consommées :**
- `MagasinExecutions` (tâche 1) ;
- `BlocsIdentifiants.prochaineProduction()` et `prochainRun()` (lot 2) ;
- `RegistreProductions` (tâche 2).

**Comportement :**
- `derniereOccurrence` : celle du magasin ; si elle est vide, `productionRepository.findFirstByChainIdAndDateProductionOrderByOccurrenceDesc` (repli sur l'archive et sur les productions d'avant la bascule).
- `chaineActive` : magasin **ou** `productionRepository.existsByChainIdAndStatusIn(PENDING, RUNNING)`.
- `existe` : magasin (`derniereOccurrence >= occurrence`) **ou** postgres.
- `creer` :
  - étapes via `stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc` ;
  - ids pris dans les blocs ;
  - sauts prévus consommés (`sautsPrevus.consommer`, qui reste dans postgres car c'est de la configuration) ;
  - `prevueLe = creneau` si le créneau est futur ;
  - `versionChaine = chain.getVersion()` ;
  - événement temps réel `PRODUCTION_UPDATED` publié comme aujourd'hui.

  Si le magasin renvoie un autre id (création concurrente ou rejeu), la production existante est renvoyée, relue dans le magasin.
- Bean conditionnel `mode=redis`.

- [ ] **Étape 1 : tests**, qui doivent échouer. `@SpringBootTest` avec les propriétés `scheduler.moteur.mode=redis` et `scheduler.moteur.magasin=memoire`. Les déclencheurs sont créés comme dans les tests existants des déclencheurs :
  - `cronCreeLaProductionDansLeMagasin` : la production et ses runs `WAITING` sont dans le magasin, avec ids ≥ 10¹². **Aucune** ligne `production` ni `run` n'est ajoutée dans postgres ;
  - `cronIdempotent` : deux passages pour le même créneau → une seule production ;
  - `cronIdempotentAvecProductionDAvantLaBascule` : une production (chaîne, date) existe dans postgres → aucune création dans le magasin ;
  - `cycliqueSauteSiProductionActiveDansLeMagasin` : la deuxième occurrence n'est pas créée tant que la première est active, et la métrique de cycle sauté est incrémentée pour un créneau passé ;
  - `cycliqueNouvelleOccurrence` : une fois la première production retirée des actives (via `transition` de la production, ou en vidant l'ensemble dans le test), l'occurrence 1 est créée ;
  - `productionsLieesCreeesEnCascade` : un lien A → B, B sans déclencheur → B est créée pour la même date et la même occurrence ;
  - `sautPrevuCreeUnRunSkipped` ;
  - `creationAnticipeePosePrevueLe`.
- [ ] **Étape 2 :** `mvn -q -o test -Dtest=CreationRedisTest` → ÉCHEC.
- [ ] **Étape 3 :** implémenter `RegistreProductionsRedis`.
- [ ] **Étape 4 :** `mvn -q -o test -Dtest=CreationRedisTest` → SUCCÈS. Puis `mvn -q -o test`, suite complète → SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): création des productions dans Redis en mode redis (#217)`.
