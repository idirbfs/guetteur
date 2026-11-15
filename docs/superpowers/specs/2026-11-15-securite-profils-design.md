# Sécurité, profils et droits par application — conception

Rédigé le 2026-11-15. Back `spring-boot/APP0000`, front `nodejs/APP0000-UI`, Keycloak du homelab (realm `infra`).

## 1. Intention

Le demandeur veut activer la sécurité de l'ordonnanceur et la relier à Keycloak, avec des **profils entièrement personnalisables gérés dans l'application** (pas dans Keycloak). Un profil est une liste **explicite** de droits ; un utilisateur reçoit un ou plusieurs profils et ses droits **s'additionnent**. Le profil ADMIN contient explicitement tous les droits, et tout nouveau droit (nouvelle application, nouveau type d'objet) y est ajouté automatiquement.

Pourquoi : la sécurité est le préalable obligatoire avant d'ouvrir le service à un client (cadrage, jalon 1), et le modèle actuel (rôles globaux `admin`/`operator`/`reader` + claim `apps`) ne permet ni lecture globale sans action, ni lecture/écriture différenciées par application, ni profils sur mesure.

## 2. Objectifs, non-objectifs, anti-objectifs

**Objectifs**
- Connexion OIDC (Keycloak, realm `infra`) pour l'interface et l'API.
- Droit = **action sur un type d'objet dans une application** (ou global pour les objets sans application).
- Page **Administration** : onglet **Profils** (créer, renommer, supprimer, cocher les droits) et onglet **Utilisateurs** (attribuer des profils, lien vers la console Keycloak).
- Profils système **ADMIN** (tous les droits) et **LECTURE_GLOBALE** (tous les droits de lecture), maintenus automatiquement.
- Un changement de profil s'applique **sans reconnexion**.
- Les boutons de l'interface reflètent les droits (masqués ou désactivés).

**Non-objectifs**
- Créer des comptes, réinitialiser des mots de passe, désactiver des comptes : cela reste dans Keycloak.
- Droits par objet (une connexion précise, un job précis) : décidé, la granularité s'arrête au type d'objet dans une application.
- Authentification des agents d'exécution : inchangée (jeton propre à l'agent).
- Groupes Keycloak comme porteurs de droits (la table `application_acl` est abandonnée).

**Anti-objectifs** (échec même si « ça marche »)
- Un admin qui s'enferme dehors (plus aucun utilisateur ADMIN).
- La production cassée entre deux PR (un push sur `main` déploie).
- Un droit modifié qui n'agit qu'à la reconnexion suivante.
- Des droits copiés dans le jeton (jeton qui grossit avec le nombre d'applications).
- Une valeur de secret, un `taskPayload` ou une URL de webhook visibles par quelqu'un qui n'a pas le droit correspondant (et jamais dans l'audit, règle existante).

## 3. Contraintes constatées

- Keycloak 26.6, `KC_HTTP_RELATIVE_PATH=/auth`. Issuer : `https://keycloak.homelab.local/auth/realms/infra`. Le realm `infra` sert déjà Gitea, Grafana, Airflow, Outline (clients confidentiels), groupe `admin`, utilisateur `mbelfares`.
- Le pod du back résout `keycloak.homelab.local` (192.168.20.100, ingress). Le certificat est signé par la **CA mkcert** : la JVM du back doit lui faire confiance pour lire les clés (JWKS).
- L'interface est servie en **HTTP** (`app0000-ui.homelab.local`, port 80). PKCE S256 exige un contexte sécurisé (`crypto.subtle`) : l'interface doit passer en **HTTPS** (certificat mkcert sur l'ingress).
- Back : `AppAuth` porte ~60 contrôles (`assertRead` ×14, `assertOperate` ×25, `assertOperator` ×3, `assertAdmin` ×10, `canAccessApplication` ×7, `allowedAppsCodes` ×4) ; `ChainVersionController` n'en a aucun (trou à combler). Le canal temps réel calcule les applications lisibles à la poignée de main (`TempsReelWebSocketHandler:69`) et accepte `?access_token=` (`FiltreJetonWebSocket`).
- Objets rattachés à une application : `Chain`, `Job`, `Connexion`, `Calendar` ; par la chaîne ou la portée : `Variable`, `JobTrigger`, `AlertRule`, `Production`/`Run`, `ChainVersion`, planning, audit. Objets globaux : `Agent`, `Environment`, `Application`.
- Migrations : dernière `V13__agents.sql` → nouvelle **`V14__…`**, compatible H2 (`MODE=PostgreSQL`) et PostgreSQL. Jamais de modification d'une ancienne migration.
- Double mapping `/api/v1/...` et `/api/...` pour tout nouveau contrôleur. Tout en français.
- Pas de Mockito (JDK 27) ; tests avec jetons construits localement (pas de Keycloak en test).

## 4. Approches envisagées

1. **Droits en base d'APP0000, vérifiés par le back à chaque requête** — Keycloak ne fournit que l'identité et l'appartenance au groupe `ordonnanceur`. Effet immédiat, réutilise les 60 contrôles existants (enrichis du type et de l'action), le front lit ses droits via `GET /api/me`. **Retenue** par le demandeur.
2. Droits recopiés dans Keycloak et portés par le jeton — jeton qui grossit (≈ 20 droits × N applications), effet seulement au jeton suivant, APP0000 doit écrire dans Keycloak. Écartée.
3. Comme 1 mais annotations `@PreAuthorize` sur chaque route — réécrit les 60 contrôles, exprime mal les règles qui dépendent de l'application de l'objet chargé. Écartée.

## 5. Conception

### 5.1 Catalogue des droits

Un droit = `(application | GLOBAL, type, action)`. Code lisible : `CHARGE-REPRISE:CONNEXION:READ`, `GLOBAL:AGENT:WRITE`. Libellé : « Lecture des connexions de CHARGE-REPRISE ».

| Portée | Type | Actions | Couvre |
|---|---|---|---|
| application | `CHAINE` | READ, WRITE | chaînes, étapes, liens, conception, versions (lecture, comparaison ; restauration = WRITE) |
| application | `JOB` | READ, WRITE | jobs (contenu, `taskPayload`) |
| application | `VARIABLE` | READ, WRITE | variables d'application et de chaîne (valeurs de secret jamais relues, règle existante) |
| application | `CONNEXION` | READ, WRITE | connexions, test de connexion (WRITE) |
| application | `CALENDRIER` | READ, WRITE | calendriers et jours |
| application | `DECLENCHEUR` | READ, WRITE | déclencheurs |
| application | `ALERTE` | READ, WRITE | règle d'alerte de chaîne |
| application | `PLANNING` | READ | planning prévisionnel |
| application | `PRODUCTION` | READ, EXECUTE | productions, runs, journaux ; EXECUTE = lancer (`fire`), relancer, reprendre, forcer OK, arrêter, suspendre/libérer |
| application | `AUDIT` | READ | historique et audit des objets de l'application |
| global | `AGENT` | READ, WRITE | agents, jetons, suspension |
| global | `ENVIRONNEMENT` | READ, WRITE | environnements |
| global | `APPLICATION` | READ, WRITE | créer, renommer, supprimer une application (READ = voir la liste complète des applications) |
| global | `ADMINISTRATION` | READ, WRITE | profils, utilisateurs, catalogue |

`EXECUTE` est séparé de `WRITE` (proposition du concepteur, à confirmer) : un opérateur relance des productions sans modifier la conception.

**Règles d'évaluation**
- Droits d'un utilisateur = **union** des droits de ses profils.
- `WRITE` implique `READ` du même type et de la même application ; `EXECUTE` implique `READ` sur `PRODUCTION`. (Le profil reste explicite : l'éditeur de profil coche READ automatiquement quand on coche WRITE ; le back applique de toute façon l'implication.)
- Une application est **visible** dans les listes si l'utilisateur a au moins un droit READ sur elle.
- Publication de conception (`PUT /chains/{id}/design`) : `CHAINE:WRITE`, plus `JOB:WRITE` si des jobs sont créés ou modifiés, `DECLENCHEUR:WRITE` si la section `triggers` est présente, `VARIABLE:WRITE` pour `variables`, `ALERTE:WRITE` pour `alertRule`. Le refus est un 403 qui nomme le droit manquant.
- Lecture de la conception : `CHAINE:READ` ; le contenu des jobs (`taskPayload`) n'est renvoyé qu'avec `JOB:READ`.
- Étape `SUB_CHAIN` vers une autre application : `CHAINE:READ` sur l'application cible à la publication.
- Job `AGENT` : choisir un agent demande `JOB:WRITE` sur l'application ; la liste des agents proposée au formulaire (nom, état) est lisible sans `GLOBAL:AGENT:READ`.

### 5.2 Modèle de données (`V14__securite_profils.sql`)

- `utilisateur` : `id`, `sujet` (claim `sub`, unique), `identifiant` (`preferred_username`), `nom`, `email`, `premiere_connexion`, `derniere_connexion`.
- `profil` : `id`, `code` (unique), `libelle`, `description`, `systeme` (bool, non supprimable), `inclusion_auto` (`AUCUNE` | `TOUT` | `LECTURE`).
- `droit` : `id`, `application_id` (nullable = GLOBAL, `ON DELETE CASCADE`), `type`, `action`, unique (`application_id`, `type`, `action`) — attention à l'unicité avec `NULL` (index partiel ou colonne de portée non nulle, au choix du constructeur, compatible H2).
- `profil_droit` (`profil_id`, `droit_id`), `utilisateur_profil` (`utilisateur_id`, `profil_id`).
- Données initiales : profils système `ADMIN` (`inclusion_auto = TOUT`) et `LECTURE_GLOBALE` (`inclusion_auto = LECTURE`).
- `DROP TABLE application_acl` (jamais utilisée par la règle).

### 5.3 Maintien automatique du catalogue

- **Création d'une application** : dans la même transaction, insertion de ses droits (un par type × action) et ajout aux profils `inclusion_auto = TOUT` (tous) et `LECTURE` (les READ).
- **Suppression d'une application** : ses droits disparaissent en cascade.
- **Au démarrage** : réconciliation idempotente (droits manquants pour les applications existantes, droits globaux, nouveaux types ajoutés au code) et ajout aux profils à inclusion automatique. C'est ce qui fait qu'un futur type d'objet arrive tout seul dans ADMIN.
- Le profil ADMIN n'est pas modifiable (ses droits ne se décochent pas) ; LECTURE_GLOBALE non plus. Les deux ne se suppriment pas.

### 5.4 Identité, accès et garde-fous

- Seuls les membres du **groupe Keycloak `ordonnanceur`** (claim `groups`) accèdent à l'API ; les autres reçoivent 403 « accès à l'ordonnanceur non accordé ».
- L'utilisateur est créé (ou mis à jour) en base à sa première requête authentifiée ; `derniere_connexion` est rafraîchie au plus une fois toutes les quelques minutes.
- **Admins initiaux** : `scheduler.security.admins-initiaux` (liste d'identifiants, ex. `mbelfares`). À chaque connexion, ils reçoivent ADMIN s'ils ne l'ont pas ; l'interface ne permet pas de le leur retirer.
- Refus de retirer ADMIN au **dernier** utilisateur qui le détient.
- Vérification du jeton : issuer + signature + audience/`azp` = client de l'interface.

### 5.5 Évaluation côté back

- `AppAuth` évolue : `assertDroit(Application, TypeDroit, Action)`, `assertDroitGlobal(TypeDroit, Action)`, `applicationsLisibles(TypeDroit)` (ensemble de codes, `*` en mode ouvert). Les ~60 appels existants sont convertis un à un vers le type concerné ; `ChainVersionController` reçoit ses contrôles.
- Les droits d'un utilisateur sont mis en cache en mémoire, invalidés à toute modification de profil, d'attribution ou du catalogue sur l'instance ; avec deux répliques, une durée de vie courte (≈ 30 s) borne l'écart.
- **Sécurité désactivée** (`scheduler.security.enabled=false`) : comportement actuel, tout est permis, l'interface ne demande pas de connexion.
- Temps réel : à la poignée de main, applications lisibles pour `PRODUCTION:READ` (événements de runs/productions) et droit `AGENT:READ` (événements d'agents). Une modification des droits d'un utilisateur ferme ses sessions temps réel (le client se reconnecte avec les nouveaux droits).
- Audit : `who` = `preferred_username` ; les changements d'administration sont audités (cible `profil <id>` / `utilisateur <id>`, droits ajoutés/retirés).

### 5.6 API (double mapping `/api/v1` et `/api`)

- `GET /api/config/securite` (public) : `{ enabled, issuer, clientId }` — l'interface se configure seule, même image pour les deux modes.
- `GET /api/me` : identité, profils, liste des codes de droits, URL de la console Keycloak des utilisateurs.
- `GET /api/admin/droits` : catalogue (groupé par application et global).
- `GET|POST /api/admin/profils`, `GET|PUT|DELETE /api/admin/profils/{id}`, `PUT /api/admin/profils/{id}/droits` (état complet voulu).
- `GET /api/admin/utilisateurs`, `PUT /api/admin/utilisateurs/{id}/profils` (état complet voulu).
- Lecture : `GLOBAL:ADMINISTRATION:READ` ; écriture : `GLOBAL:ADMINISTRATION:WRITE`.

### 5.7 Interface

- Connexion OIDC code + PKCE, déclenchée seulement si `/api/config/securite` dit `enabled`. En-tête `Authorization: Bearer` par intercepteur ; 401 → reconnexion ; 403 → message clair ; rafraîchissement silencieux du jeton ; déconnexion et nom de l'utilisateur dans l'en-tête. Le temps réel passe déjà le jeton (`access_token`).
- Menu : rubrique **Administration** visible avec `GLOBAL:ADMINISTRATION:READ`.
- **Profils** : liste ; éditeur en matrice (lignes = applications + « Global », colonnes = types × actions, cases à cocher), raccourcis « tout cocher pour cette application », « lecture seule pour cette application », recherche d'application ; profils système en lecture seule.
- **Utilisateurs** : liste (identifiant, nom, dernière connexion, profils en pastilles), édition des profils, bouton **« Gérer les comptes dans Keycloak »** qui ouvre la page des membres du groupe `ordonnanceur` dans la console (`https://keycloak.homelab.local/auth/admin/master/console/#/infra/groups/<id>/members`, URL fournie par `/api/me`).
- Partout : directive qui masque ou désactive les actions selon les droits (`/api/me`), pour éviter des boutons qui finissent en 403.

### 5.8 Keycloak et infrastructure

- Realm `infra` : client public `app0000-ui` (code + PKCE S256, redirections `https://app0000-ui.homelab.local/*`, origines web), groupe `ordonnanceur` (ajouter `mbelfares`), mapper « Group Membership » → claim `groups` (sans chemin complet), mapper d'audience. Script idempotent `scripts/keycloak-ordonnanceur.sh` (API d'administration ; identifiants passés par variables d'environnement, jamais écrits dans le dépôt).
- Interface en HTTPS : TLS mkcert sur l'ingress `app0000-ui.homelab.local`.
- Back : confiance dans la CA mkcert pour la JVM ; `scheduler.security.enabled=true`, `issuer-uri=https://keycloak.homelab.local/auth/realms/infra` dans `k8s/deployment.yaml`.

### 5.9 Ordre de livraison (un push sur `main` déploie)

1. **PR back** : modèle, catalogue, `AppAuth` par droits, API d'administration et `/api/me`, `/api/config/securite`. Sécurité toujours désactivée en prod → aucun changement visible.
2. **PR front** : connexion OIDC conditionnelle, pages Administration, boutons selon droits. Sans effet tant que la sécurité est coupée.
3. **Keycloak + infra** : script Keycloak, TLS de l'interface, CA dans la JVM. Essai local complet contre le vrai Keycloak avec la sécurité activée.
4. **PR d'activation** : `k8s/deployment.yaml` (sécurité activée), nettoyage des réglages de charge et du mot de passe en clair de `k8s/`.

## 6. Laissé au constructeur

Représentation exacte de l'unicité avec portée globale, bibliothèque OIDC du front, mécanisme de cache, mise en forme de la matrice, découpage des tâches et des tests (une matrice de tests « route × droit manquant → 403 » est attendue pour chaque contrôleur).

## 7. Décisions du concepteur après relecture (à vérifier par le demandeur)

- **Appels internes** : le moteur (tick, réveil, sous-chaînes, agents) n'appelle pas `AppAuth` ; seuls les contrôleurs le font. Avec la sécurité activée, toute requête HTTP hors routes publiques est authentifiée par la chaîne de filtres ; le repli « pas d'authentification = tout permis » d'`AppAuth` ne vaut que sécurité désactivée. Le pod `pilote-charge` et l'outillage de campagne de charge ne sont pas couverts : à désactiver ou à doter plus tard d'un client Keycloak de service.
- **Effet immédiat sur toutes les répliques** : un compteur de version de la sécurité en base (une ligne, incrémentée à toute modification de profil, d'attribution ou du catalogue) est relu à chaque requête ; le cache local est vidé quand il change. Pas de délai de 30 s. Les sessions temps réel d'un utilisateur dont les droits changent sont fermées (chaque réplique compare la version à son prochain battement).
- **Admins initiaux** : toujours ADMIN, non retirable (affiché verrouillé). La règle « dernier ADMIN » compte les admins initiaux. Sécurité activée avec `admins-initiaux` vide : le back refuse de démarrer (message explicite).
- **Utilisateur sans profil** : `/api/config/securite` (public) et `/api/me` répondent 200 à tout membre du groupe ; l'interface affiche « Aucun droit : demandez un profil à un administrateur ». Toutes les autres routes : 403.
- **Profils fournis** : seulement ADMIN et LECTURE_GLOBALE ; l'éditeur propose « dupliquer un profil » et les raccourcis par application (lecture seule / tout) pour créer vite les autres.
- **Sous-chaînes** : `PRODUCTION:EXECUTE` vérifié sur l'application de la chaîne lancée par l'utilisateur ; la production fille est créée par le moteur (pas de contrôle) ; la publication vérifie `CHAINE:READ` sur l'application cible.
- **Jeton** : le back valide issuer, signature et `azp = app0000-ui` (pas de mapper d'audience). `preferred_username` et `email` viennent des scopes par défaut `profile`/`email`. Le mapper `groups` est posé sur le scope dédié du seul client `app0000-ui` : les jetons de Gitea, Grafana, Airflow et Outline ne changent pas.
- **Suppression d'une application** : ses droits partent en cascade, l'audit de la suppression mentionne le nombre d'attributions retirées, le compteur de version est incrémenté.

## 8. Réponses du demandeur et suites

- **Durcissement des exécuteurs** (environnement du SHELL, filtrage HTTP, droit séparé pour SHELL/SSH/SQL_SCRIPT, `JOB:WRITE` ⇒ accès aux secrets de l'application) : **projet suivant**, juste après celui-ci. D'ici là, le demandeur est le seul utilisateur de l'application ; l'activation de la sécurité ne protège donc pas encore contre un utilisateur qui écrit des jobs.
- **Préaffectation des utilisateurs avant leur première connexion** : hors périmètre (un seul utilisateur aujourd'hui). Choix du concepteur.
- **`EXECUTE` séparé de `WRITE`** pour les productions : conservé (coût faible, évite de refaire le catalogue plus tard). Choix du concepteur.
