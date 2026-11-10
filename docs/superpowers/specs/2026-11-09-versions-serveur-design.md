# Versions de conception côté serveur (approche C, partie back)

Date : 2026-11-09. Suite de `2026-11-09-editeur-graphique-design.md` (§6 point 15 : « les noms `/chains/{id}/versions` sont réservés »). Périmètre : **lire** les versions d'une chaîne, les **comparer**, et **revenir** à l'une d'elles. Rien côté front ; « mise en production d'une version » (activation, promotion entre environnements) reste hors périmètre : l'instantané immuable sert aux deux interprétations.

## 1. Routes

Toutes sous `/api/v1/chains/{id}/versions` et `/api/chains/{id}/versions` (double mapping, contrôleur `ChainVersionController`).

| Route | Droit | Rôle |
|---|---|---|
| `GET /versions?page&size` | `assertRead` (application de la chaîne) | Liste paginée, plus récente d'abord, sans contenu |
| `GET /versions/{numero}` | `assertRead` | Une version : métadonnées + instantané |
| `GET /versions/compare?from=a&to=b` | `assertRead` | Différences structurées entre deux versions |
| `POST /versions/{numero}/restore` | `assertOperate` | Retour arrière = nouvelle version |

Chaîne ou version inconnue : 404. `size` borné à 200 (défaut 50), `page` >= 0 (sinon 400), comme `/audit`. `compare` sans `from` ou `to` : 400.

## 2. Numérotation, version courante

`chain.version` est aussi incrémentée par les écrans hérités (étapes, liens, déclencheurs…) **sans** instantané : la liste peut avoir des trous et la version courante peut n'avoir aucun instantané. Décision : la liste ne fabrique rien ; l'enveloppe porte `currentVersion` (valeur de `chain.version`) et chaque élément un booléen `current` (vrai si son numéro est la version courante). Le retour arrière exige `version` = `chain.version` (verrou optimiste, comme `PUT /design`) : il écrase l'état courant, y compris des modifications héritées jamais publiées (leur trace reste dans l'audit).

## 3. Lecture et secrets

L'instantané garde le `taskPayload` des jobs (il peut contenir des jetons : en-têtes HTTP, scripts) mais jamais de valeur de variable secrète ni d'URL de webhook (`webhookConfigured` seulement). **Décision** : l'API de lecture n'ajoute aucune donnée sensible et **masque** le `taskPayload` pour qui n'a pas le droit d'écriture sur l'application (`assertOperate` : rôle admin ou operator, et application accessible) ; il est alors remplacé par `"***"` (null reste null) et la réponse porte `payloadsMasked: true`. Un opérateur voit les payloads, y compris ceux d'anciennes versions (un jeton retiré depuis y figure peut-être encore : même niveau de confiance que `PUT /design`). Mode sécurité désactivé : tout le monde est opérateur (homelab ouvert). La comparaison calcule les différences sur les valeurs réelles puis masque ce qu'elle renvoie : un lecteur voit « le payload a changé » sans son contenu. Les libellés de changements (audit) ne contiennent déjà ni payload, ni secret, ni URL.

## 4. Contrats de lecture

**Liste** : `{items:[{numero, createdAt, who, comment, status, kind, restoredFrom, current, changeCount, changes}], page, size, total, currentVersion}`. `kind` = `PUBLISH` ou `RESTORE` ; `restoredFrom` = numéro source (null si `PUBLISH`) ; `changes` = les 10 premiers libellés lisibles, `changeCount` = leur nombre total. Les libellés viennent de l'entrée d'audit (`PUBLISH_CHAIN_DESIGN` / `RESTORE_CHAIN_VERSION`, cible `chain <id>`, détail `versionApres`) : sans entrée d'audit, liste vide et `kind` = `PUBLISH`.

**Version** : mêmes champs que l'élément de liste (avec `changes` complet) plus `payloadsMasked` et `snapshot` (l'objet de `ChainSnapshotService` : `chain, steps, jobs, dependencies, triggers, variables, alertRule`).

**Comparaison** : `{from, to, identical, payloadsMasked, unavailable, chain, steps, jobs, dependencies, triggers, variables, alertRule}`.
- Chaque section de liste est `{added:[objet], removed:[objet], modified:[{key, label, changes:[{field, from, to}]}]}`.
- Clés d'appariement : étapes, jobs, déclencheurs par `id` ; liens par `<dependsOnStepId>><stepId>` (prérequis puis étape ; les objets d'un lien portent en plus `stepName` et `dependsOnStepName`) ; variables par `name` (l'id change si la variable est supprimée puis recréée). Une étape supprimée puis recréée sous un autre id apparaît donc comme retirée + ajoutée.
- `chain` : `{changes:[…]}` (nom de la chaîne à la date de chaque version). `alertRule` : `{changed, from, to, changes}` (`from`/`to` nuls = pas de règle).
- `unavailable` : sections absentes d'un des deux instantanés (anciens instantanés d'avant E2 sans `triggers`/`variables`/`alertRule`) : non comparées plutôt que fausses.
- L'ordre des étapes n'est pas comparé (l'instantané n'a pas de position propre, seulement l'ordre du tableau).

## 5. Retour arrière

`POST /versions/{numero}/restore`, corps `{version, comment?, sharedJobs?, secretValues?}` ; réponse 200 `{version, restoredFrom, warnings:[…]}`. La restauration **publie** l'état de la version choisie : nouvelle version `version + 1`, instantané et audit `RESTORE_CHAIN_VERSION` (cible `chain <id>`, détail `{versionSource, versionAvant, versionApres, changes, warnings}`) ; jamais de réécriture de l'historique. Commentaire de la version : `comment` s'il est fourni, sinon « Retour à la version N ».

Même chemin que la publication (`ChainDesignService`, une transaction, ordre des verrous inchangé : ligne `chain` par le CAS de version, puis le reste) : 400 (version attendue absente, commentaire > 500, problèmes de conception, avec la même liste `problems`), 409 si `version` est périmée, 409 si une production de la chaîne est `PENDING`/`RUNNING`, 409 si un job partagé à modifier sert une autre chaîne en cours. L'état voulu est reconstruit **après** le CAS, sous verrou, à partir de l'instantané et de l'état courant, puis validé et appliqué par `ChainDesignValidator`/`ValidateurDesSections`/`ChainDesignApplier`/`ApplicateurDesSections` (aucune règle dupliquée). Les sections `triggers` et `variables` sont envoyées en entier ; `alertRule` selon §5.5. Une section absente de l'instantané (ancien format) reste inchangée.

### 5.1 Étapes et liens
- Étape de l'instantané encore active dans la chaîne : même id (nom, job, ordre rétablis). Les étapes actuelles absentes de l'instantané sont retirées si elles ont des runs, supprimées sinon (règle habituelle de la publication).
- Étape devenue **retirée** (ou supprimée) depuis : elle n'est jamais ressuscitée (le validateur interdit de modifier une étape retirée et ses runs restent à son nom) : une **nouvelle** étape de même nom est créée ; l'historique de l'ancienne reste attaché à l'ancienne. Les liens sont reconstruits entre les étapes de l'instantané (ids actuels).
- Ordre : celui du tableau `steps` de l'instantané.

### 5.2 Jobs
Le job d'une étape est comparé à l'instantané (champs de l'instantané ; `description` et `enabled` n'y figurent pas : valeurs actuelles conservées).
- Identique : utilisé tel quel. Même job, champs modifiés depuis : **rétabli en place** s'il n'est utilisé par aucune autre chaîne ; sinon selon `sharedJobs` : `REFUSE` (défaut, 400 `job.sharedJobs` qui nomme le job et les chaînes), `MODIFY` (rétabli pour toutes les chaînes, comme `confirmShared`), `DUPLICATE` (une copie rétablie sert cette étape, l'original reste intact ; chaque étape reçoit sa propre copie).
- Job d'une autre application modifié depuis : 400 (règle de la publication).
- Job **supprimé** depuis : recréé (champs de l'instantané, application de la chaîne, description vide, actif) ; un job supprimé que plusieurs étapes partageaient est recréé une fois par étape (les noms de job ne sont pas uniques).
- Type inconnu de l'instantané (type de job disparu) : 400 `job.type`.
- Job SQL_SCRIPT/SSH dont la connexion (champ `connexion` du payload, résolue à l'exécution) n'existe plus dans l'application : **avertissement** (`warnings`), pas d'échec : le moteur ne résout les connexions qu'au lancement.

### 5.3 Déclencheurs
Déclencheur de l'instantané encore présent sur la chaîne : même id (donc `lastFiredAt` conservé, rien n'est déclenché) ; supprimé depuis : recréé. Ceux ajoutés depuis sont supprimés (section complète). Calendrier disparu : 400 `calendarId` (règle de la publication) ; on ne retire jamais un calendrier en silence.

### 5.4 Variables (portée CHAIN)
Appariement par id, sinon par nom. Variable non secrète : valeur de l'instantané. Variable **secrète** (valeur absente de l'instantané, jamais inventée) : si une variable de ce nom existe encore, **sa valeur actuelle est conservée** (devenue non secrète depuis : sa valeur actuelle devient secrète) ; si elle n'existe plus, la valeur doit être fournie dans `secretValues` (`{"NOM":"valeur"}`), sinon 400 `variable:<NOM>` qui liste ce qu'il faut redemander. Une valeur fournie dans `secretValues` l'emporte sur l'actuelle. Les valeurs ne sont jamais écrites dans l'audit, les avertissements ni l'instantané.

### 5.5 Règle d'alerte
Règle de l'instantané : `onFailure`, `onOverrun`, `overrunFactor` rétablis. **L'URL du webhook n'est jamais modifiée** par un retour arrière (absente de l'instantané : on conserve l'actuelle) ; un avertissement signale l'écart si l'instantané indiquait `webhookConfigured` différent de l'état actuel. Instantané **sans** règle (`null`) : si la chaîne a une règle, elle est neutralisée (`onFailure` et `onOverrun` à faux, facteur par défaut ; une règle n'est jamais supprimée) ; sinon section non envoyée.

### 5.6 Hors périmètre du retour arrière
Nom et description de la chaîne (pas dans la conception), `description` et `enabled` des jobs (pas dans l'instantané), `lastFiredAt`, productions et runs, connexions.

## 6. Découpage

`ChainVersionController` (routes) → `ChainVersionService` (lecture, droits, masquage, résumés d'audit) + `ComparateurDeVersions` (différences, pur) ; `ChainDesignService.restaurer` (orchestration transactionnelle, extraction des étapes communes avec `publish`) + `ReconstructeurDeConception` (instantané + état courant -> `DesignRequest` et avertissements). DTO : `web/VersionDto.java`.

## 7. Tests

`ChainVersionReadTest` (liste, pagination, lecture, 404, double mapping), `ChainVersionCompareTest`, `ChainVersionSecretsTest` (faux secret, faux webhook, faux payload), `ChainVersionAclTest` (sécurité activée), `ChainRestoreTest` (nouvelle version, contenu identique, audit, 409 version périmée / production en cours, étape retirée, job partagé, job supprimé, secrets conservés ou redemandés, webhook conservé), `ChainRestoreConcurrencyTest` (H2) et `ChainRestorePostgresTest` (PostgreSQL embarqué) : deux restaurations simultanées, une seule gagne. Un cas ACL du retour arrière est dans `ChainVersionAclTest`.
