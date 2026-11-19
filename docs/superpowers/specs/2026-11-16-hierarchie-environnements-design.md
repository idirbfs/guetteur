# Hiérarchie VTOM : environnements > applications > jobs

> **Amendement 2026-11-19** : il n'y a **pas de notion de groupe**. L'ancien regroupement disparaît complètement (ni étiquette `groupe`, ni table `groupe`, ni renommage `Application → Groupe`). Voir `2026-11-19-suppression-regroupement-design.md`, qui remplace les passages de cette spec qui parlent de `groupe`.

Statut : **projet à valider** (aucun code). Demandeur : réponses du 2026-11-16 (voir « Décisions prises »).

## 1. Vocabulaire cible

| Terme | Sens | Aujourd'hui |
|---|---|---|
| **Environnement** | regroupement d'applications ; porte des droits | table `environment` (code, description), reliée à rien |
| **Application** | **un graphe de jobs et d'arêtes** (comme VTOM) ; porte déclencheurs, variables, versions, productions | s'appelle « chaîne » (`chain`) |
| **Job** | appartient à **une seule application** ; non partagé | catalogue partagé par application (`job.application_id`), réutilisable par plusieurs chaînes |
| **Lien d'application** | dépendance exécutable entre deux applications du même environnement | n'existe pas (seule l'étape « sous-chaîne » existe) |

L'ancien niveau « application » (code + droits + regroupement de chaînes) disparaît comme niveau : il est conservé comme **étiquette** (`groupe`) sur les applications migrées.

## 2. Décisions prises (demandeur)

1. Un environnement est un regroupement d'applications. Les applications sont reliées entre elles par un graphe ; double-clic sur une application ouvre son graphe de jobs.
2. **Liens entre applications = vraies dépendances exécutables** (pas seulement dérivées des sous-chaînes).
3. Droits **par environnement et par application**, héritage : un droit sur l'environnement vaut pour toutes ses applications ; un droit sur une application s'ajoute (pas de refus).
4. Les applications existantes vont dans l'environnement **`_OLD_`** ; chaque chaîne existante devient une application.
5. Les pages **Chaînes** et **Jobs** sont supprimées : le job s'affiche sous son application.
6. Les jobs ne sont plus partagés : un job utilisé par plusieurs chaînes est **dupliqué** à la migration.

## 3. Modèle de données cible

**Renommage interne décidé** (demandeur, 2026-11-16) : le code et la base parlent le même langage que l'interface. Ordre, en deux renommages mécaniques sans changement de comportement (la suite de tests de ~1 200 tests est le filet) :
1. ancienne `Application` (regroupement) → `Groupe` (table `groupe`, entité `Groupe`) ; elle disparaît à la fin de la migration (§7) ;
2. `Chain` → `Application` : tables `chain`→`application`, `chain_step`→`application_step` (ou `job_node`), `chain_dependency`→`step_dependency`, `chain_version`→`application_version`, `chain_draft`/`chain_proposal`→`application_draft`/`application_proposal` ; services, contrôleurs, DTO, événements temps réel, audit (`chain <id>` → `application <id>`), et routes (`/api/v1/chains/**` → `/api/v1/applications/**`).
Les anciennes routes `/chains` restent un alias le temps du déploiement coordonné front/back, puis sont retirées.

- `environment(id, code UNIQUE, description)` : inchangé ; `_OLD_` créé par la migration.
- (après renommage) `application.environment_id NOT NULL` ; nom **unique par environnement** ; `chain.groupe` (étiquette, ex. l'ancien code `CHARGELOAD`). `chain.application_id` (ancien regroupement) est conservé en lecture seule jusqu'à la fin de la migration, puis supprimé.
- `job.application_id NOT NULL` (propriétaire : la nouvelle application) remplace l'ancien `job.application_id` (regroupement) ; nom unique par application. Une étape ne référence plus qu'un job de sa propre application.
- `application_link(id, from_application_id, to_application_id, condition, UNIQUE(from,to))` : même environnement, sans cycle ; `condition` = `ON_SUCCESS | ON_FAILURE | ALWAYS` comme les liens d'étapes.
- Variables : portées `ENVIRONNEMENT` et `APPLICATION` (ex-`CHAIN`) ; l'ancienne portée application est copiée dans chaque application issue d'elle.
- Calendriers et connexions : rattachés à l'**environnement** ; le préfixe de nommage des secrets devient le code de l'environnement (pour `_OLD_`, l'ancien code d'application reste accepté).
- Agents : inchangés (globaux).

## 4. Droits

- Portées : `GLOBAL`, `<ENV>` (environnement), `<ENV>/<APP>` (application). Codes : `<portée>:<TYPE>:<ACTION>`.
- Types **d'environnement** : lecture, écriture (applications, calendriers, connexions), MEP. Types **d'application** : les types actuels (CHAINE→APPLICATION, JOB, VARIABLE, DECLENCHEUR, ALERTE, PLANNING, PRODUCTION, AUDIT, MEP).
- Résolution : droit effectif sur une application = droit sur son application OU sur son environnement (`DroitsEffectifs.applicationsAvec` étendu).
- **Migration des profils** : un droit sur l'ancienne application `FIN` devient un droit sur **chaque application issue de `FIN`** (portée `_OLD_/<nom>`), **pas** sur tout l'environnement `_OLD_` : sinon un utilisateur de `FIN` verrait aussi les applications issues d'autres anciennes applications. Écart volontaire avec « droit sur l'environnement `_OLD_` » ; l'administrateur peut ensuite regrouper.

## 5. Moteur : liens entre applications

- Une **production** reste unique par application et par date. Une production de B (date D) peut avoir des prédécesseurs : les productions des applications A telles que `A → B`, **même date D** (décalage éventuel plus tard).
- Création : par les déclencheurs de B (inchangé) **ou** automatiquement quand une production de prédécesseur est créée (B sans déclencheur propre).
- Barrière : tant que tous les prédécesseurs ne sont pas terminés, la production de B reste `PENDING` (ses runs `WAITING`). Quand ils le sont : conditions satisfaites (production OK pour `ON_SUCCESS`, KO pour `ON_FAILURE`, `ALWAYS`) → B démarre ; sinon la production de B passe en **`SKIPPED`** (nouveau statut) comme un run sauté.
- Création du lien : refus des cycles et des liens entre environnements. Reprise d'une production : B n'est pas relancée automatiquement (l'opérateur reprend B).
- Écran : alerte et durée prévue inchangées, par application.

## 5 bis. Un job peut mettre son application en erreur

Aujourd'hui, une production finit en erreur dès qu'un run est `DONE_KO` ou `ABORTED`, même si une branche « si échec » l'a traité. Deux capacités, décidées ensemble :
1. **Propagation par job** : `job.propager_erreur` (booléen, **vrai par défaut** = comportement actuel). Faux : le job peut échouer (ses branches « si échec » partent, ses reprises s'appliquent) sans que l'application finisse en erreur (« job non critique »). `RunScheduler.reconcile` ne compte que les runs `DONE_KO` dont le job propage, plus tout `ABORTED` (arrêt opérateur).
2. **Action « mettre l'application en erreur »** : nouveau type de job `ERREUR_APPLICATION` (comme les portes : évalué par le moteur, sans exécuteur). Quand ses prérequis sont satisfaits, son run passe `DONE_OK` (il ne déclenche pas de branche « si échec ») et la production reçoit `en_erreur = true` avec le message du payload (`{"message":"…"}`, variables comprises) ; la production finit alors `DONE_KO` même si tous les runs sont OK. Placé typiquement dans une branche « si échec » ou en fin de graphe pour un incident métier. Alerte « échec de production » inchangée, le message figure dans les détails.
Interface : case « Son échec met l'application en erreur » dans le tiroir du job (cochée par défaut) ; carte dédiée comme les portes ; la revue de proposition et l'historique montrent le motif.

## 6. Interface

- Menu gauche : `Environnement ▸ Application ▸ Jobs`, jobs chargés par pages, pastille d'état agrégée, recherche, état déplié mémorisé, filtré par les droits.
- Page d'environnement : **graphe des applications et de leurs liens** (éditable, mêmes gestes que l'éditeur de jobs) ; double-clic = graphe de l'application (éditeur actuel).
- Suppression des pages Chaînes et Jobs (+ rubriques du menu) ; les jobs se gèrent dans l'éditeur d'application.
- Administration : environnements (CRUD, rattachement), matrice des droits par portée.

## 7. Migration (une seule, transactionnelle, rejouable en test)

1. Créer `_OLD_`.
2. Pour chaque chaîne : `environment_id = _OLD_`, `groupe = ancien code`.
3. Pour chaque job utilisé par k chaînes : k exemplaires, étapes réaffectées ; jobs inutilisés : supprimés (liste dans le journal d'audit).
4. Variables, calendriers, connexions : copiés vers les nouvelles portées.
5. Profils : droits recopiés (§4). Versions de conception (`chain_version`) et productions conservées telles quelles.

## 8. Plan par phases (chacune livrable, tests verts)

| Phase | Contenu | Risque |
|---|---|---|
| P0 | Renommages internes (Application→Groupe, Chain→Application, routes avec alias), **aucun changement de comportement** | moyen (grand diff mécanique, filet de tests) |
| P1 | Modèle + migration + API « applications » (environnement, jobs propres) | élevé (données de production) |
| P2 | Droits environnement/application + migration des profils | élevé (sécurité) |
| P3 | Liens entre applications + moteur + `SKIPPED` | élevé (moteur) |
| P4 | Menu arbre, graphe d'environnement, double-clic | moyen |
| P5 | Suppression des pages Chaînes et Jobs, nettoyage | faible |
| P6 | Erreur d'application par job (§5 bis) : propagation + type `ERREUR_APPLICATION` ; **indépendante, livrable dès P0** | faible à moyen |

Chaque phase s'accompagne d'une sauvegarde de la base avant déploiement et d'un essai de la migration sur une copie.

## 9. Points à valider
1. ~~Noms internes inchangés~~ → **renommage interne décidé** (§3).
2. Droits migrés au niveau application et non environnement (§4).
3. Calendriers et connexions au niveau environnement (§3).
4. Liens : même date de production, conditions comme les étapes, création automatique ou par déclencheur propre (§5).
