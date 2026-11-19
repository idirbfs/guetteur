# Suppression de l'ancien regroupement « application » (hiérarchie à trois niveaux)

Statut : **décidé par le demandeur le 2026-11-19**, implémentation lancée sans questions (« on verra à mon retour si des choses à corriger »). Les choix ci-dessous marqués **[à relire]** ont été tranchés par l'agent et sont à confirmer.

Complète et **remplace en partie** `2026-11-16-hierarchie-environnements-design.md` (§1, §3, §7, §8 de cette spec sont amendés ici).

## 1. Modèle cible (décision du demandeur)

Trois niveaux, et seulement trois :

| Niveau | Contenu | Code actuel |
|---|---|---|
| **Environnement** | le niveau le plus haut ; **un graphe d'applications** (liens d'applications) ; porte calendriers, connexions, ressources et droits d'environnement | `environment` |
| **Application** | **un graphe de jobs** ; porte déclencheurs, variables, versions, productions, droits d'application | `chain` (renommage interne plus tard) |
| **Job** | appartient à une seule application | `job` (`chain_id`) |

**Il n'y a pas de notion de groupe.** L'ancien regroupement (table `application` : code, nom ; colonnes `application_id` partout) **disparaît complètement** : pas d'étiquette `chain.groupe`, pas de table `groupe`, pas de renommage `Application → Groupe`. L'étape P0 de l'ancienne spec (« Application → Groupe ») est annulée.

## 2. Ce qui disparaît

- Table `application` et `application_id` de `chain`, `job`, `calendar`, `connexion`, `droit`.
- `chain.groupe` (étiquette).
- `audit_log.application_code` et `realtime_event.application_code` (filtres d'accès par ancien code).
- Portée de variable `APPLICATION` (ancien regroupement) : déjà copiée en `CHAIN` par V21 ; la migration recopie ce qui manque puis supprime.
- Droits de portée « code d'ancien regroupement » (`<CODE>:<TYPE>:<ACTION>`) : convertis (§4) puis supprimés. Les seules portées restantes : `GLOBAL`, `ENV:<code>`, `APP:<id>`.
- Routes `/api/v1/applications` et `/api/applications` (CRUD de l'ancien regroupement), entité `Application`, `ApplicationRepository`, `ApplicationController`. Les routes `/applications` sont ainsi libérées pour le renommage `Chain → Application` (phase suivante).
- Paramètres `applicationId` (ancien regroupement) des listes : jobs, chaînes, connexions, calendriers, productions, variables. Remplacés par `environmentId` et/ou `chainId`.
- `EnvironnementAncien` comme mécanisme de rattachement des écrans hérités ; la création d'un environnement ne crée plus de regroupement de même code.

## 3. Rattachements après suppression

- **Application (chaîne)** : `environment_id NOT NULL` (inchangé). Nom unique par environnement (409 par `ChainController`, sans l'exception « même groupe » de `_OLD_`).
- **Job** : `chain_id NOT NULL`. Création d'un job = dans une application (`chainId` obligatoire dans `JobRequest` à la création). Nom unique par application. Les jobs créés depuis V21 par les écrans hérités (`chain_id` nul) sont rattachés par la migration comme V21 (application de plus petit id qui l'utilise, copies pour les autres) ; un job sans aucune étape ni run est **supprimé** (liste des noms dans l'audit `MIGRATION_SANS_REGROUPEMENT`).
- **Connexion** : `environment_id NOT NULL`, nom **unique par environnement**. Résolution d'une connexion = nom dans l'**environnement de l'application qui exécute le run** (chaîne de la production). V42 copie une connexion désignée par un job dont l'application est déjà dans un autre environnement (mêmes colonnes et `secret_ref`, ancien code en `prefixe_secret_herite`), renommée `<nom> (<code>)` en cas de conflit avec un autre ancien regroupement (payload réécrit), et la liste dans l'audit.
- **Calendrier** : `environment_id NOT NULL`, nom unique par environnement.
- **Ressource** : déjà par environnement (inchangé).

### Doublons de noms dans `_OLD_` [à relire]

Deux anciens regroupements pouvaient avoir une connexion (ou un calendrier) de même nom ; dans `_OLD_` ce serait un doublon. La migration garde le nom pour la plus ancienne (plus petit id) et renomme les autres en `<nom> (<ancien code>)` (puis `#<id>` si besoin), et **réécrit le champ `connexion` du `taskPayload` des jobs** concernés (jobs dont l'application venait de ce regroupement). Les instantanés `chain_version` ne sont pas réécrits (immuables) : restaurer une version antérieure à la migration peut donc demander de corriger le nom de connexion, la validation le signale. Les calendriers sont référencés par id : seul le nom change.

### Préfixe des secrets [à relire]

Règle cible : la `secretRef` d'une connexion commence par le **code de l'environnement** (en minuscules, comme aujourd'hui pour le code d'application). Pour ne casser aucune connexion existante, la migration fige l'ancien code dans `connexion.prefixe_secret_herite` (nul pour les connexions créées ensuite) : une connexion migrée accepte l'un ou l'autre préfixe. Ce n'est pas un groupe : une donnée de compatibilité, non exposée en lecture, qui disparaîtra quand les secrets auront été renommés.

## 4. Droits

Portées restantes : `GLOBAL`, `ENV:<code>` (toutes les applications de l'environnement, présentes et futures, et ses objets d'environnement), `APP:<id>` (une application). Résolution : droit sur l'application OU sur son environnement (inchangé, V23).

Migration des profils (Java, transactionnelle, `securite_version` incrémentée) :
1. Droit d'ancien regroupement `X:<TYPE>:<ACTION>` avec un type **d'application** (`CHAINE`, `JOB`, `VARIABLE`, `DECLENCHEUR`, `ALERTE`, `PLANNING`, `PRODUCTION`, `AUDIT`, `MEP`) → le même droit `APP:<id>` sur **chaque application issue de X** (comme prévu par l'ancienne spec §4 : pas d'élargissement à tout `_OLD_`).
2. Type **d'environnement** (`CONNEXION`, `CALENDRIER`, `RESSOURCE`) → `ENV:<code>` de chaque environnement qui contient une application, une connexion ou un calendrier issus de X. **[à relire] élargissement assumé** : dans `_OLD_`, un droit de connexion sur `FIN` devient un droit sur toutes les connexions de `_OLD_` (pas de portée plus fine possible sans groupe). Les profils concernés sont listés dans l'audit `MIGRATION_SANS_REGROUPEMENT` pour que l'administrateur vérifie.
3. Les droits d'ancien regroupement sont ensuite supprimés (et leurs liens de profil par cascade). Profils système (`ADMIN`, `LECTURE_GLOBALE`) : inchangés (inclusion automatique).
4. `CodeDroit.parse` refuse désormais une portée qui n'est ni `GLOBAL`, ni `ENV:`, ni `APP:`.

Type global `APPLICATION` : conservé, sens « toutes les applications » (`READ` = toutes visibles, `WRITE` = créer/supprimer une application dans n'importe quel environnement). Créer une application dans un environnement reste possible avec `ENV:<code>:CHAINE:WRITE`.

## 5. Audit et temps réel

- `audit_log` : `application_code` remplacée par `environment_code` (+ `chain_id` quand la cible est une chaîne ou un de ses éléments). Reprise des lignes existantes : `chain <id>` → chaîne et son environnement ; `job <id>` → chaîne propriétaire ; sinon environnement de même code que l'ancien code s'il existe, sinon `_OLD_`. Filtre d'accès : `AUDIT:READ` sur l'application (`APP:<id>`) ou l'environnement (`ENV:<code>`) ; lignes sans environnement = `GLOBAL:AUDIT:READ` (ou `ADMINISTRATION`) seulement.
- `realtime_event` : `application_code` supprimée ; filtre par `environment_code` et identifiant de chaîne (déjà présents ou ajoutés). Contrat WebSocket inchangé (aucun champ de trame ne change).

## 6. API (contrat final après la suppression, V44)

Retiré :
- Champs JSON : `application` (objet de l'ancien regroupement) sur `Chain`, `Job`, `Calendar`, `Connexion` ; `groupe` sur `Chain`, sur `GET /environments/{id}/applications` et sur les résultats de recherche d'application ; `applicationId` dans les corps de création de chaîne, de job (champ ignoré dans `fields` des conceptions), de calendrier et de connexion ; `applicationCode` des vues planning (`ChainPlan`, `Difference`), propositions et brouillons ; champ `application` des lignes de la page Runs (et filtre `applications`, répartition `repartitions.application` des statistiques) ; `DroitVue.application` de `GET /admin/droits` renommé `portee`.
- Routes `/api/v1/applications` et `/api/applications` (CRUD de l'ancien regroupement). Paramètres `applicationId` de `GET /chains` et de `GET /productions` (remplacés par `environmentId`).
- Portée de variable `APPLICATION` (400), droits `<CODE>:<TYPE>:<ACTION>` (portées restantes `GLOBAL`, `ENV:<code>`, `APP:<id>`), étiquette de métrique `application` (devient `environnement`).

Ajouté ou rendu obligatoire :
- `environmentId` (corps de `POST /chains`, **obligatoire**, 400 sinon ; `PUT /chains/{id}` : absent = inchangé), `chainId` (création de job, obligatoire). Les champs sont **à plat**, pas d'objet `environment` : `environmentId` et `environmentCode` sur `Chain`, `Calendar`, `Connexion` ; `chainId` sur `Job`.
- Listes : `GET /chains?environmentId=`, `GET /jobs?chainId=&environmentId=`, `GET /connexions?environmentId=` (obligatoire), `GET /calendars?environmentId=`, `GET /productions?environmentId=&chainId=`, `GET /runs?environnements=&chaines=`.
- Vues : `environmentCode` (planning `ChainPlan`/`Difference`, propositions, brouillons, compteurs d'exploitation) ; `GET /environments/{id}/applications` : `[{id,name,etat,x,y,environmentCode}]`.
- Sous-chaînes : payload `{"chain":"nom","environment":"CODE"}` (défaut : environnement de la chaîne parente) ; `application` (ancien nom du champ) est lu comme un code d'environnement, **refusé** s'il n'en désigne aucun (V43 a réécrit en `chainId` les payloads par nom + ancien code, sauf cible introuvable ou ambiguë, listée dans l'audit) ; `environment` et `application` ensemble sont refusés.
- Export/import/promotion (`PortabiliteService`, `schedctl`) : l'archive désigne l'environnement par son code ; le champ `groupe` des archives antérieures est ignoré à la lecture ; l'instantané de proposition d'un import n'écrit plus `applicationId` dans les champs de job.

## 7. Déploiement

Changement de contrat **non rétrocompatible** pour le front (`/applications`, `application.code`, `applicationId`). Ordre : sauvegarde de la base → fusion et déploiement du **back** → fusion et déploiement du **front** aussitôt (fenêtre courte où l'ancien front n'affiche plus correctement certaines listes). La migration est transactionnelle et rejouée en test sur H2 et PostgreSQL embarqué.

## 8. Plan par phases (remplace §8 de l'ancienne spec)

| Phase | Contenu | État |
|---|---|---|
| P1, P2, P3, P6 | modèle environnements, droits ENV/APP, liens, erreur d'application | livrées |
| **S1** | suppression de l'ancien regroupement : back (cette spec) | en cours |
| **S2** | front aligné (plus d'`/applications` héritée, plus de groupe) | en cours |
| P0' | renommage interne `Chain → Application` (le script `scripts/renommer-chain-en-application.py` doit perdre son étape « Application → Groupe ») | après S1/S2 |
| P4, P5 | menu arbre, graphe d'environnement, suppression des pages Chaînes et Jobs | après |
