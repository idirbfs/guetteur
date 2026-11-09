# Reprise de session — éditeur graphique des chaînes (APP0000 back + APP0000-UI front)

Rédigé le 2026-11-09 pour l'agent (ou la session) qui prend la suite. Lis ce fichier en entier, puis `CLAUDE.md`, puis la spec et le plan cités ci-dessous. Tout est en **français** (code, commentaires, messages, textes d'interface).

## 1. Le projet en deux phrases

APP0000 est un ordonnanceur de jobs « style VTOM » (back Java 21 / Spring Boot 3.4 / PostgreSQL + Flyway, dépôt Gitea `spring-boot/APP0000`) avec un front Angular 21 (dépôt `nodejs/APP0000-UI`). Le demandeur veut concevoir un ordonnancement complet (étapes, jobs, dépendances, déclencheur, variables, alertes) **en dessinant**, le publier en une fois, et que **chaque modification soit tracée dans l'audit** (qui a fait quoi).

Documents de référence (tous dans `docs/superpowers/`) :
- `specs/2026-11-08-exploitation-design.md` : refonte « Exploitation » (déjà livrée : reprise, forcer OK, variables, alertes, durée prévue).
- `specs/2026-11-09-editeur-graphique-design.md` : **conception de l'éditeur** (autorité). Les « choix de conception » §6 sont numérotés et cités dans le code et les revues.
- `plans/2026-11-09-editeur-graphique.md` : plan en 15 tâches (E0 = tâches 1-8 back ; E1 = 9-13 front ; E2 = 14-15 back+front).

## 2. État exact (2026-11-09)

| Tranche | Contenu | État |
|---|---|---|
| E0 back | publication atomique `PUT /chains/{id}/design`, `chain_version`, audit, étapes retirées, verrous | **Fusionné et déployé** (PR #11 du back) |
| E1 front | page « Concevoir », graphe d'édition, liens, tiroir d'étape/job, brouillon local, publication | **Fusionné** (PR #7 du front) |
| E2 back (tâche 14) | sections déclencheurs / variables CHAIN / règle d'alerte dans la publication ; filtre `GET /audit?target=` ; `markFired` ciblé ; écrans hérités versionnés | **Fait, relu 2 fois, NON poussé** : worktree `/home/idir/git/APP0000-wt-e2`, branche `feat/editeur-e2`, commits `736d8a6`, `eb68bae`, `eef7b4e` (+ le commit de cette doc). 242 tests verts |
| E2 front (tâche 15) | tiroir « ⚙ Chaîne », onglet Historique, `Draft` étendu | **Fait, revue INTERROMPUE, NON poussé** : clone `/home/idir/git/APP0000-UI`, branche `feat/editeur-e2`, commits `09e2cf5`, `cfb4f2e`, `a61f1b6`, `2f3f260`. 288 tests verts, build OK. La revue de la tâche 15 (sous-agent `abd1b0eaec75c8c16`) a été coupée par une limite d'appels API avant son verdict |
| Toggle Exploitation / Conception | demande du 2026-11-09, voir §4 | **Pas commencé** |

Autres branches/worktrees : `/home/idir/git/APP0000` (dépôt principal, branche `docs/editeur-graphique`, ancienne), `/home/idir/git/APP0000-wt-e0` (E0 fusionné — **contient les outils : Maven et la CA dans `.superpowers/tools/`**, à ne pas supprimer avant d'avoir déplacé ou de savoir les retélécharger). Un `git stash` local du dépôt principal contient le travail gelé sur les **agents d'exécution** (`pom.xml` websocket + migration `agent_node`, à renommer `V9__…` car V8 est pris).

Les **journaux de la méthode** (décisions « Ruling », mineurs différés, rapports de tâche) sont dans les dossiers git-ignorés `…/.superpowers/sdd/2026-11-09-editeur-graphique/` du worktree back E2 et du clone front. Lis `progress.md` dans chacun : c'est la mémoire détaillée (pourquoi telle décision, ce qui a été différé).

## 3. Ce qu'il reste à faire, dans l'ordre

1. **Finir la revue de la tâche 15** (front E2). Relancer le sous-agent (`SendMessage` à `abd1b0eaec75c8c16`) ou redispatcher une revue (`opus`) avec : fidélité au contrat du back (format JSON d'un déclencheur renvoyé par `GET /triggers` : l'implémenteur a **supposé** `calendar` objet et heures en chaînes — à vérifier dans `domain/JobTrigger.java` + sérialisation ; **une erreur ici casse toute publication de déclencheur**), corps des sections (`TriggerDesign/VariableDesign/AlertRuleDesign`, section présente = état complet), secrets (jamais affichés ni stockés ni dans l'historique), indices des problèmes (`trigger:<i>`, `variable:<i>`, `alertRule`, `<i>` = index dans la liste ENVOYÉE), `fromJSON` versionné (anciens brouillons E1), XSS de l'historique, accessibilité. Puis **une seule vague de correction**, **une re-revue ciblée**, comme pour E0/E1.
2. **Vague finale back E2** (petite) : `TriggerController.delete` sans contrôle de cible (déplacement concurrent) → reprendre le contrôle de `update` (409) ; sondes de verrou manquantes (POST déclencheur, PUT alerte) dans `ChainDesignLockTest`.
3. **Pousser et ouvrir les PR** (back d'abord, puis front), jamais de merge local ni sur `main` : voir §6. Mettre à jour `CLAUDE.md` (déjà fait dans cette doc pour l'éditeur). Le demandeur fusionne lui-même dans Gitea (le push sur `main` déploie en production).
4. **Toggle Exploitation | Conception** (demande du 2026-11-09, voir §4) — front seulement, 1 à 2 tâches, PR séparée.
5. **Placement libre des boîtes** (demande du 2026-11-09) : ~3-4 tâches. Colonnes `pos_x`/`pos_y` facultatives sur `chain_step` (migration `V9`), dans la publication/instantané/audit ; front : glisser les cartes, tracé des liens maison (dagre ne fait plus le chemin), bouton « Réorganiser automatiquement », le graphe d'exploitation réutilise les positions. Décision à valider : une publication qui ne contient que des déplacements ne doit pas être refusée pendant une production et ne compte pas comme changement de conception dans l'audit.
6. **Hiérarchie VTOM** (environnements > applications > jobs, applications chaînées entre elles) — **brainstorming d'abord** (skill `superpowers:brainstorming`). Ce qui est connu : la table `environment` existe mais n'est reliée à rien ; le chaînage de jobs existe déjà (étapes + dépendances) ; pour chaîner des applications, deux conceptions ont été chiffrées — **B recommandée** : un type d'étape « sous-chaîne » (nouveau `JobType`, exécuteur qui crée une production fille et attend sa fin, ~4-5 tâches, risque moyen) contre **A** : dépendances entre chaînes (logique entre productions, dates, calendriers, reprise : ~8-10 tâches, risque élevé). Questions à poser au demandeur : une application = un seul graphe ? à quoi sert un environnement (regroupement, droits, vraie cible dev/prod) ? quelle date de production quand deux applications sont chaînées ?
7. Après : approche C (versions côté serveur : liste/comparaison/retour arrière, « mise en production d'une version » — la table `chain_version` et l'instantané immuable de chaque publication sont déjà là), agents d'exécution distants (gelé), projet sécurité/rôles (**préalable obligatoire avant d'ouvrir le service à un client**).

## 4. Demande en cours : toggle Exploitation | Conception

Le demandeur n'aime pas la navigation actuelle (page « Concevoir » séparée, bouton « Concevoir » sur l'écran Chaînes). Il veut **« juste un toggle »** entre la production (**à renommer « Exploitation »**) et la conception. Compréhension validée dans la conversation, **sauf une question restée ouverte** :
- Un seul écran « Exploitation » dans le menu (l'ancienne route `/production` redirige). En haut : sélecteur de chaîne + toggle `Exploitation | Conception`.
- Exploitation = l'écran actuel (liste des productions + graphe de lecture). Conception = le même graphe de la chaîne choisie, éditable (composants E1/E2 existants : toolbar, tiroir d'étape, popover de lien, tiroir « ⚙ Chaîne », Historique, publication). Plus de page ni de bouton « Concevoir ».
- **Question ouverte** (à poser/confirmer) : en Conception, quelle chaîne ? Proposition : le sélecteur du haut sert aux deux modes et le choix persiste quand on bascule. Alternative : partir d'une liste de chaînes.
- Garde la sortie de conception sûre : le garde `canDeactivate`/`beforeunload` et le brouillon local doivent survivre au basculement de mode (un brouillon non publié ne doit jamais être perdu en silence en passant en Exploitation).

## 5. Décisions structurantes (à respecter, elles viennent des revues)

**Back**
- **Ordre de verrous : la ligne `chain` d'abord** (`ChainRepository.lockById`), puis étapes/liens/productions/runs/déclencheurs/variables/alerte. Tous les chemins qui écrivent ces objets le respectent (publication, CRUD hérité, `TriggerScheduler.createProductionIfAbsent`, `OperatorService` rerun/resume/forceOk). Ne jamais introduire un chemin qui verrouille une ligne fille avant la chaîne (deadlocks PostgreSQL prouvés par tests).
- **Version de la chaîne** : `chain.version` (`updatable = false`, ne change que par `UPDATE` ciblé : `bumpVersion` pour les écrans hérités, `compareAndBump` pour la publication). Une publication avec une version périmée → 409. **Tout écran hérité qui modifie un élément rattaché à une chaîne bumpe la version** (étapes, liens, déclencheurs de la chaîne, variables CHAIN, règle d'alerte).
- **Étapes retirées** : une étape qui a des runs n'est jamais supprimée (`retired = true`) ; ignorée des nouvelles productions et des lectures de conception ; ses dépendances sont gardées pour l'historique ; le moteur ne l'attend que si la production a un run pour elle.
- **Publication** : tout est validé AVANT la première écriture (`DesignValidationException` → 400 `{error, problems:[{ref, field, message}]}`), une seule transaction, refus 409 si une production de la chaîne est `PENDING`/`RUNNING` (et pour un job partagé modifié par une autre chaîne en cours), `chain_version.snapshot` immuable par publication, audit `PUBLISH_CHAIN_DESIGN` avec `changes` lisibles.
- **Secrets et audit** : jamais de valeur de secret, de `taskPayload` ni d'URL de webhook dans l'audit ; l'instantané garde le `taskPayload` (nécessaire à un futur retour arrière) mais **ni les valeurs de secrets ni l'URL du webhook** (`webhookConfigured: bool`). Tout futur endpoint de lecture des versions devra restreindre l'accès ou masquer.
- **Audit des écrans hérités** : cible `chain <id>` pour les déclencheurs de chaîne, variables CHAIN et règle d'alerte (l'onglet Historique filtre `target=chain <id>`) ; jobs : `job <id>` ; variables d'application / déclencheurs de job inchangés.
- **Moteur** : `TriggerScheduler.markFired` est un `UPDATE` ciblé de `last_fired_at` (ne réécrit pas le déclencheur). Ne pas revenir à un `save` d'entité.
- **Sections de la publication** : section présente = état complet voulu ; absente = inchangée ; `alertRule` = upsert seulement ; refs d'étapes réservées (`trigger:*`, `variable:*`, `alertRule`).

**Front**
- Le `Draft` (`src/app/design/draft.ts`) est pur côté DOM, immuable (état gelé), réactif par un signal interne ; undo/redo par instantanés ; `toRequest(baseVersion)` part de **la version dont le brouillon est issu** (jamais la dernière version lue : un brouillon périmé doit être refusé par le back, pas écraser).
- Pendant une publication l'édition est `inert` ; un 409 « version périmée » est reconnu par le **début du message** (le back n'a pas de champ `code` : à ajouter plus tard).
- Un job partagé (autres chaînes OU autres étapes de la chaîne) impose le choix « Modifier pour toutes » / « Dupliquer pour cette étape » ; usage inconnu = traité comme partagé.
- Couleurs de conception par TYPE de job (SHELL indigo `#7c83f0`, HTTP rose `#e06fa8`, K8S_JOB sable `#c99a6b`), jamais les couleurs d'état ; type de lien = style de trait.
- Une section (déclencheurs/variables/alerte) n'est envoyée que si elle diffère de l'état publié.

**Décisions encore EN ATTENTE du demandeur** (à lui reposer)
1. Garde « production en cours » (409) sur les anciens écrans CRUD d'étapes/liens : aujourd'hui modifier un lien pendant une production en change le déroulement (noté spec §8).
2. `rerunProduction` relance aussi les runs d'une étape retirée depuis : acceptable ?
3. Champ `code` sur les 409 du back (le front reconnaît le conflit de version par le début du message).
4. Nombres non entiers de job (1,5) probablement tronqués par le back au lieu d'être refusés.
5. Validation de la syntaxe cron dans l'ancien écran Déclencheurs (seule la publication la fait).

**Mineurs différés** (E2 ou PR de nettoyage) : détail dans les `progress.md` ; en bref : aria-live empilées (page/graphe/tiroir), poignées de lien de 9 px (cible tactile), `<title>` dupliqué des cartes, durcissement de `fromJSON`, `chainId` lu une seule fois dans `chain-editor.ts`, annonces d'annulation répétées, fichiers volumineux (`design-graph.ts`, `step-drawer.ts`, `chain-editor.ts`), course rare à la création de la règle d'alerte (500 au lieu de 409), `bumpVersion` vide le contexte JPA (vigilance si association LAZY).

## 6. Comment travailler ici (environnement et méthode)

**Environnement de la machine** (pas de Docker, JDK/Maven/Node hors PATH)
- JDK : `~/.jdks/openjdk-27.0.1.0.3` (le projet cible Java 21 ; **pas de Mockito** dans les nouveaux tests — l'auto-attachement avertit mais marche, ne pas écrire de mocks ; PostgreSQL via `embedded-postgres` zonky, voir `AbstractPostgresTest`).
- Maven 3.9.11 : plus de copie permanente. Dans `/home/idir/git/APP0000-wt-e0/.superpowers/tools/apache-maven-3.9.11` tant que ce worktree existe ; sinon télécharger `https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.9.11/apache-maven-3.9.11-bin.tar.gz` dans un dossier git-ignoré. Les `env.sh` des workspaces `.superpowers/sdd/…/` posent `JAVA_HOME` et `PATH`.
- Node 20.20.2 : `export PATH=$HOME/.nvm/versions/node/v20.20.2/bin:$PATH` ; front : `npx ng test --watch=false` (Vitest/jsdom), `npx ng build`. Le Dockerfile du front utilise Node 22.
- **Gitea** : `gitea.homelab.local` ne se résout pas depuis la machine. IP de l'ingress `192.168.20.100` (`kubectl get svc -n ingress-nginx`). CA mkcert : `kubectl get cm mkcert-ca -n gitea-runner -o jsonpath='{.data.ca\.crt}' > ca.crt`. Git : `git -c http.curloptResolve=gitea.homelab.local:443:192.168.20.100 -c http.sslCAInfo=<ca.crt> -c "http.extraHeader=Authorization: Basic <base64 user:mot-de-passe>" push -u origin <branche>`. API/PR : `curl --cacert ca.crt --resolve gitea.homelab.local:443:192.168.20.100 -u <user:mdp> …/api/v1/repos/<owner>/<repo>/pulls`. Dépôts : `spring-boot/APP0000`, `nodejs/APP0000-UI`. **Ne jamais désactiver la vérification TLS.** Les identifiants admin ont été donnés par le demandeur dans la conversation : ils ne sont écrits nulle part, les lui redemander (ne pas les copier dans un fichier ni un commit).
- **Fin de branche = toujours une PR Gitea** (le demandeur fusionne lui-même, un push sur `main` déploie en production). Back avant front. Les messages de commit finissent par `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>` et les descriptions de PR par `🤖 Generated with [Claude Code](https://claude.com/claude-code)`.
- Le scratchpad de session disparaît ; mettre les outils et fichiers temporaires dans un dossier git-ignoré du worktree (`.superpowers/`, ajouté à `.git/info/exclude`).

**Méthode** (skills `superpowers`, voir leurs SKILL.md) : `brainstorming` (conception, une question à la fois, maquettes via le compagnon visuel) → `writing-plans` → `subagent-driven-development` : un sous-agent implémenteur par tâche (brief extrait par `scripts/task-brief`, rapport écrit dans un fichier), une revue de tâche (conformité + qualité), boucle de correction (≤ 5 tours, l'implémenteur d'origine est repris par `SendMessage`), revue finale de branche, **une seule vague de correction**, **une seule re-revue ciblée**. Le contrôleur ne corrige pas lui-même : il tranche, consigne chaque décision (`Ruling: … — pourquoi — coût si faux`) dans `progress.md` et les remonte au demandeur à la fin (« Rulings I made »). Modèles : sonnet pour les tâches mécaniques et revues simples, opus pour verrous/transactions/interactions complexes et revues finales. **Toujours préciser `model`** à chaque dispatch.
- **Les sous-agents peuvent être coupés par une limite d'appels API** (erreur 429 « 5-hour limit ») : leur travail est sauvegardé ; les relancer par `SendMessage` (« reprends où tu t'es arrêté ») plutôt que d'en créer un nouveau.
- Les revues ont trouvé de vrais défauts à chaque tranche (deadlocks, courses moteur/publication, écrasements silencieux, fuites de secrets, jobs partagés) : **ne pas sauter les revues**.

## 7. Fichiers clés

Back (`src/main/java/com/homelab/app/`) : `web/ChainDesignController`, `web/DesignDto`, `scheduler/ChainDesignService` (+ `ChainDesignValidator`, `ChainDesignApplier`, `ChangementsDePublication`, `ChainSnapshotService`, `PlanDePublication`), sections E2 : `scheduler/ValidateurDesSections`, `ApplicateurDesSections`, `PlanDesSections`, `web/ReglesDeDeclencheur`, `web/ReglesDAlerte` ; `web/ChainController` (CRUD hérité, verrou + bump), `web/AuditController` (`?target=`), `web/AuditDiff`, `web/OperatorIdentity`, migration `V8__editeur_graphique.sql`. Tests : `ChainDesign*Test`, `ChainDesignPostgresTest`, `ChainDesignLockTest`, `EcransHeritesSectionsTest`.

Front (`src/app/`) : `design/` (`draft.ts`, `draft-sections.ts`, `design-graph.ts`, `design-layout.ts`, `edge-popover.ts`, `step-drawer.ts`, `chain-settings.ts` + `trigger-form.ts`/`variable-list.ts`/`alert-form.ts`, `history-tab.ts`, `published-state.ts`, `job-tone.ts`), `pages/chain-editor.ts` (page, publication, brouillon local `chain-draft:<id>`), `pages/production.ts` (écran d'exploitation, graphe), `graph/` (graphe de production, `layout.ts` dagre — ne pas le modifier pour l'éditeur), `api.ts`, `models.ts`, `http.interceptor.ts` (erreurs normalisées `ApiError`, corps brut dans `.error`).

## 8. Prompt à donner à la session suivante

Voir la fin de la conversation qui a produit ce fichier ; version de référence :

```
Tu reprends le chantier « éditeur graphique des chaînes » (ordonnanceur APP0000 : back /home/idir/git/APP0000, front /home/idir/git/APP0000-UI). Lis d'abord, dans cet ordre : docs/superpowers/HANDOFF-editeur-graphique.md (dans le worktree back E2 : /home/idir/git/APP0000-wt-e2/docs/superpowers/), puis CLAUDE.md, puis la spec docs/superpowers/specs/2026-11-09-editeur-graphique-design.md et les fichiers progress.md des dossiers .superpowers/sdd/2026-11-09-editeur-graphique/ du worktree back E2 et du clone front. Réponds en français.
Contexte : E0 (back) et E1 (front) sont fusionnés. E2 est terminé mais NON poussé (back : /home/idir/git/APP0000-wt-e2, branche feat/editeur-e2 ; front : /home/idir/git/APP0000-UI, branche feat/editeur-e2) ; la revue de la tâche 15 (front) a été interrompue.
Fais, dans l'ordre, sans me redemander entre les étapes sauf pour les 4 cas d'arrêt de la méthode : (1) finir la revue de la tâche 15 puis une vague de correction + une re-revue ; (2) la petite vague finale back (voir §3.2 du handoff) ; (3) pousser les deux branches et ouvrir les PR Gitea (back d'abord) — demande-moi les identifiants Gitea ; (4) ensuite le toggle Exploitation | Conception (§4 : confirme-moi d'abord la question ouverte sur le choix de la chaîne). Utilise la méthode du handoff (§6) : sous-agents avec model explicite, revues, un seul tour de correction final, rulings consignés dans progress.md et listés à la fin. Ne saute jamais les revues. Avant tout, vérifie l'état réel des PR et des branches (git, API Gitea), car ce document peut avoir vieilli.
```
