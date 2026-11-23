# Moteur Redis, lot 12 : actions opérateur en mode redis (#226), plan de réalisation

> **Pour les agents :** sous-compétence REQUISE : superpowers:subagent-driven-development. Les étapes utilisent des cases (`- [ ]`).

**But :** en mode `redis`, les actions de l'opérateur (maintenir, libérer, sauter, arrêter un run ou une production, forcer OK, écrire directement un statut, reprendre, relancer tout) agissent sur l'état du magasin d'exécution (scripts atomiques), plus sur la table `run`. L'audit et les contrats REST sont inchangés. Une production déjà archivée (absente de Redis) est rechargée dans le magasin avant l'action.

**Architecture :**
- Le port `MagasinExecutions` gagne un bloc « actions opérateur » : `agirSurRun(production, run, action, ...)`, `agirSurProduction(production, action, ...)`, `localiserRun(runId)`, `recharger(...)`, `retirerRechargee(...)`, `estForce(...)`, `epoch(...)`. Un résultat typé `ResultatAction` (code + statut du run avant l'action) laisse la couche supérieure produire les mêmes messages 409/400 qu'aujourd'hui.
- `MagasinMemoire` (verrou par production) et `MagasinRedis` (deux scripts : `operateur-run.lua`, `operateur-production.lua`, plus `localiser-run.lua` et `recharger.lua`) donnent les mêmes garanties ; une suite de contrat commune (`ContratActionsOperateur`) les rejoue toutes les deux.
- `OperateursRedis` (`execution/moteur`, présent seulement en mode redis) porte la logique de l'`OperatorService` : verrou de la chaîne, lecture de la production (rechargement si archivée), arrêt réel par l'exécuteur, appel du script, audit, événements temps réel, entités `Run`/`Production` renvoyées. `OperatorService` lui délègue en tête de chaque méthode (même mécanisme que `RunStateService` -> `GardeRedis`) ; en mode postgres rien ne change.
- Port `ArchiveProductions` (relecture d'une production close) avec une implémentation sur les tables `production`/`run` (`ArchivePostgres`) : elle couvre les productions d'avant la bascule. Le marquage « réactivée » de la ligne d'archive est un point d'accroche pour le lot 9.

**Pile :** Java 21, Spring, Lettuce et Lua (lots 1 à 5).

**Conception :** `docs/superpowers/specs/2026-11-23-moteur-redis-design.md` §5.7. Feuille de route : lot 12.

## Contraintes globales

- Mode `postgres` inchangé : `OperatorService` ne délègue que si `OperateursRedis` existe ; aucun test existant ne change de comportement.
- Aucun secret, aucun `taskPayload` dans une clé Redis. Les traces ajoutées aux détails (« forcé par alice ») sont bornées à 500 caractères (la fin est conservée).
- Ordre de verrous inchangé : ligne `chain` (postgres) d'abord, puis le magasin.
- Aucun nouveau réglage (`SchedulerProperties` et `application.properties` ne bougent pas).
- Français dans le code, les commentaires et les messages.

## Décisions de conception

1. **Une action = un script.** Chaque script vérifie les statuts, écrit le run (et la production si besoin), sort le run du circuit d'exécution (file de prêts, prise, échéance de retry, correspondance `runProd`, place K8S), ajoute l'événement et réinscrit la production à évaluer. Il rend un code et le statut d'avant.
2. **Sortie du circuit.** Un run maintenu, sauté, arrêté ou remis à zéro est retiré de `app0000:pret:<type>`, de `app0000:prises`, de `app0000:echeances` (`retry:<p>:<r>`) et de `app0000:runProd` ; la place K8S est rendue s'il était `RUNNING` ou pris. Sans cela, un retry échu relancerait un run maintenu, et le compteur K8S fuirait.
3. **Reprise.** Mêmes règles qu'en postgres : 409 si un run est `RUNNING`, si la production est `PENDING`/`RUNNING`, si elle n'est ni `DONE_KO` ni `ABORTED`, ou si rien n'a échoué sans mise en erreur. Runs `DONE_KO`/`ABORTED`/`SKIPPED` (sauf saut opérateur) remis `WAITING` compteurs à zéro ; production `RUNNING`, `enErreur` effacé et runs `ERREUR_APPLICATION` `DONE_OK` réévalués ; production réinscrite parmi les actives et à évaluer. Le marquage `force` est conservé.
4. **Forcer OK.** `DONE_KO`/`ABORTED` -> `DONE_OK`, `force=1`, fin posée si absente ; les `SKIPPED` de propagation repartent `WAITING` ; une production close est rouverte (`RUNNING`) si elle était `DONE_KO`/`ABORTED` ou si un run a été remis en attente.
5. **Écriture directe de statut.** `DONE_OK`/`DONE_KO`/`RUNNING`/`WAITING` depuis n'importe quel statut ; même règles de réouverture qu'en postgres. `RUNNING` ne lance rien (correspondance `runProd` posée, place K8S prise pour qu'une sortie la rende).
6. **Relance complète.** Tous les runs `WAITING` compteurs à zéro, sauts opérateur effacés, runs créés pour les étapes ajoutées depuis (identifiants par `BlocsIdentifiants`), `versionChaine` mise à jour, production `PENDING`. Comme en postgres, la mise en erreur de la production n'est pas effacée. Un run `AGENT` `RUNNING` refuse la relance (409) ; le verrou agent précis revient avec le lot 13.
7. **Arrêt d'une production.** Tous les runs actifs `ABORTED`, production `ABORTED`, retirée des actives et à évaluer, ajoutée au flux d'archivage. Une production déjà close est refusée (409) : en postgres la ligne était réécrite, ici elle est déjà dans le flux d'archivage.
8. **Localiser un run.** Les routes `/runs/{id}/...` ne portent que l'identifiant du run : `localiserRun` cherche `runProd`, puis les productions actives, puis le flux d'archivage ; sinon l'archive postgres. Le balayage des actives est un coût assumé (action rare) ; l'index `idx:*` du lot 10 le remplacera.
9. **Production archivée.** `OperateursRedis` relit l'archive, appelle `recharger` (idempotent : refusé si la production existe déjà, un `epoch` est incrémenté, la clé d'unicité est reposée) puis exécute l'action. Si l'action est refusée, `retirerRechargee` supprime les clés de la production rechargée (rien à archiver de nouveau). Une réouverture (reprise, forçage) incrémente aussi `epoch` : **contrat pour le lot 9**, l'archiveur ne purge les clés que si la production est encore close avec l'`epoch` lu.
10. **Entités renvoyées.** `Run` et `Production` non persistés, construits depuis le magasin (`SourceConfiguration.construireRun`, `ChainRepository`). `startedAt`/`endedAt` de la production ne sont pas lus avant le lot 10 (`LecteurExecutions`).
11. **Temps réel.** Événements publiés explicitement (comme `OperatorService`) ; le lot 11 les tirera du flux, un doublon est inoffensif (indices sans donnée).
12. **Sauts prévus.** L'existence d'une production (refus 409) passe par `RegistreProductions.derniere`, valable dans les deux modes.

## Points de vigilance pour la relecture

1. Aucun run maintenu, sauté, arrêté ne reste dans une file, une prise ou une échéance ; le compteur K8S ne fuit pas.
2. Aucune écriture postgres sur `run`/`production` en mode redis (hors audit).
3. Une action refusée ne laisse pas de production rechargée orpheline, et ne la modifie pas.
4. La réouverture d'une production close change l'`epoch` (protection contre la purge par l'archiveur).
5. Les messages d'erreur et les codes HTTP sont ceux du mode postgres.
6. Mode postgres : aucun test existant ne change.

---

### Task 1 : port, magasin mémoire et contrat

**Fichiers :** `execution/MagasinExecutions.java` (bloc ajouté en fin d'interface), `execution/ActionRun.java`, `execution/ActionProduction.java`, `execution/ResultatAction.java`, `execution/ProductionArchivee.java` (nouveaux), `execution/memoire/MagasinMemoire.java` ; tests `execution/ContratActionsOperateur.java`, `execution/ActionsOperateurMemoireTest.java`.

- [ ] **Étape 1 : contrat de test (rouge).** Scénarios : maintenir/libérer (retiré de la file, retry annulé, K8S rendu) ; sauter (marqué, aval « terminé OK », production réinscrite) ; arrêter un run `RUNNING` ; forcer OK (production rouverte, skipped remis `WAITING`, `force`) ; définir un statut (4 cibles) ; reprendre (409 selon l'état, `enErreur` effacé, `force` conservé) ; relancer tout (nouveaux runs, sauts effacés) ; arrêter la production ; `localiserRun` ; `recharger` idempotent + `retirerRechargee` + `epoch`.
- [ ] **Étape 2 :** `mvn test -Dsurefire.forkCount=1 -Dtest=ActionsOperateurMemoireTest` -> ÉCHEC de compilation (méthodes absentes).
- [ ] **Étape 3 :** types, interface, `MagasinMemoire`.
- [ ] **Étape 4 :** même commande -> SUCCÈS.
- [ ] **Étape 5 :** commit `feat(moteur): actions opérateur dans le port et le magasin mémoire (#226)`.

### Task 2 : scripts Lua et magasin Redis

**Fichiers :** `redis/operateur-run.lua`, `redis/operateur-production.lua`, `redis/localiser-run.lua`, `redis/recharger.lua`, `redis/retirer-rechargee.lua` (nouveaux), `execution/redis/MagasinRedis.java` (bloc ajouté), `execution/redis/ScriptsLua.java` si un script rend une liste (déjà `executerListe`) ; test `execution/ActionsOperateurRedisTest.java` (Redis réel, `-Dtest.redis.url`).

- [ ] **Étape 1 :** sous-classe Redis du contrat (rouge : méthodes non implémentées).
- [ ] **Étape 2 :** scripts et `MagasinRedis`.
- [ ] **Étape 3 :** `mvn test -Dsurefire.forkCount=1 -Dtest=ActionsOperateurRedisTest -Dtest.redis.url=redis://127.0.0.1:16387/8` -> SUCCÈS.
- [ ] **Étape 4 :** commit `feat(moteur): scripts Lua des actions opérateur (#226)`.

### Task 3 : `OperateursRedis`, archive et délégation

**Fichiers :** `execution/ArchiveProductions.java`, `execution/moteur/ArchivePostgres.java`, `execution/moteur/OperateursRedis.java` (nouveaux), `scheduler/OperatorService.java` (délégation), `web/OperatorController.java` (droit par chaîne résolue par le service) ; tests `execution/moteur/OperateursRedisTest.java` (service + REST, moteur), `execution/moteur/RepriseProductionArchiveeTest.java`.

- [ ] **Étape 1 :** tests en mode redis (magasin mémoire) : forcer OK, reprise, saut, maintien/libération, arrêt, statut, relance, REST (`force-ok`, `skip`, `resume`), audit, moteur (`cycle()`) qui termine la production après reprise ; `repriseDUneProductionArchivee`. Rouge.
- [ ] **Étape 2 :** implémentation.
- [ ] **Étape 3 :** tests -> SUCCÈS, puis les tests d'opérateur postgres (`ForceOkTest`, `ResumeProductionTest`, `SautEtapeTest`, `OperatorLockingTest`, `OperatorRaceTest`) pour vérifier l'absence de régression.
- [ ] **Étape 4 :** commit `feat(moteur): actions opérateur en mode redis, rechargement d'une production archivée (#226)`.

### Task 4 : documentation et vérification

- [ ] `CLAUDE.md` : phrase courte au paragraphe moteur Redis.
- [ ] `mvn test` complet, relecture indépendante (code-review high), corrections, retest.
- [ ] Commit `docs(moteur): lot 12 dans CLAUDE.md (#226)`.

## Ce qui se branchera après fusion

- **Lot 9 (archive)** : `ArchiveProductions.marquerReactivee` (ligne d'archive à remplacer) ; purge conditionnée au statut clos et à l'`epoch` ; l'archiveur remplace (et non ignore) une production déjà archivée puis réactivée.
- **Lot 10 (lectures)** : `localiserRun` par index, `startedAt`/`endedAt` de la production renvoyée.
- **Lot 11** : événements tirés du flux (supprimer la publication explicite).
- **Lot 13** : arrêt d'un run `AGENT` (verrou agent), refus de relance précis.
- **Lot 8** : libération des jetons de ressources à l'écriture directe de statut.
