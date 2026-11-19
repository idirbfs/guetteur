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
- **Connexion** : `environment_id NOT NULL`, nom **unique par environnement**. Résolution d'une connexion par un job = nom dans l'**environnement de l'application du job**.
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

## 6. API (contrat après la suppression)

- Champs JSON retirés : `application` (objet de l'ancien regroupement) sur `Chain`, `Job`, `Calendar`, `Connexion` ; `groupe` sur `Chain` et `GET /environments/{id}/applications` ; `applicationId` dans les corps de création de chaîne, calendrier, connexion. `applicationCode` des vues (planning, propositions, brouillons) remplacé par `environmentCode`.
- Ajoutés ou rendus obligatoires : `environmentId` (calendrier, connexion, chaîne), `chainId` (création de job). Champs `environment` `{id, code}` exposés sur `Chain`, `Calendar`, `Connexion` ; `chainId` sur `Job`.
- Listes : `GET /jobs?chainId=&environmentId=`, `GET /chains?environmentId=`, `GET /connexions?environmentId=` (obligatoire), `GET /calendars?environmentId=`, productions filtrées par `environmentId`/`chainId`.
- Export/import/promotion (`PortabiliteService`, `schedctl`) : l'archive désigne l'environnement par son code, plus de code d'application.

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
