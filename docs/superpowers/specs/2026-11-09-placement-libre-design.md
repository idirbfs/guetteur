# Placement libre des boîtes de l'éditeur (back APP0000)

Date : 2026-11-09 · Statut : réalisé (branche `feat/placement`) · Suite de `2026-11-09-editeur-graphique-design.md` dont il remplace le choix §6.10 (« pas de position persistée »).

## 1. Intention

Le concepteur déplace librement les étapes d'une chaîne dans le graphe ; la disposition est conservée par le serveur et revient à l'ouverture, dans l'éditeur comme dans le graphe d'exploitation. Ce document ne couvre que le back ; le front (glisser, tracé des liens, « Réorganiser automatiquement ») est une tranche à part.

## 2. Contrat

### 2.1 Écriture : `PUT /chains/{id}/design`

Chaque étape du corps peut porter `x` et `y` :

```json
{"version": 7, "steps": [{"ref": "s1", "id": 12, "name": "Extraire", "job": {"id": 3}, "x": 120.5, "y": -40}]}
```

- `x` et `y` sont des nombres JSON (décimaux acceptés), **finis**, de valeur absolue **≤ 100 000**, et vont **ensemble** : l'un sans l'autre est refusé.
- Les deux absents (ou `null`) = **position inchangée** (convention du projet : élément absent = inchangé). Une étape sans position en base le reste ; une étape déjà placée garde sa place. Un ancien client (E1/E2 sans placement) qui republie la conception ne détruit donc aucune disposition.
- Pas de remise à `NULL` par l'API : « Réorganiser automatiquement » est un calcul du front qui renvoie de vraies coordonnées.
- Une étape **nouvelle** peut être créée avec sa position.
- Valeurs invalides : 400 `{error, problems:[{ref, field, message}]}` avec `ref` = référence de l'étape et `field` = `x` ou `y` (pour une position incomplète, la coordonnée manquante) ; aucune écriture. `"NaN"`, `"Infinity"` (chaînes que Jackson convertit) et les dépassements numériques (`1e999`) sont refusés comme les valeurs hors bornes. Un `x` qui n'est pas un nombre du tout (`"abc"`, objet, booléen) échoue à la désérialisation : 400 de Spring (corps d'erreur standard, sans `problems`), comme pour tout corps mal formé.

Réponse (inchangée) : `{"version": N+1, "steps":[{"ref","id","jobId"}], "triggerIds":[], "variableIds":[]}`. **La `version` renvoyée est la nouvelle base de l'éditeur**, y compris après un déplacement seul (le compteur a bougé, voir §3.2).

### 2.2 Lecture

Il n'existe pas de `GET /chains/{id}/design` : l'éditeur et le graphe d'exploitation lisent `GET /chains/{id}/steps` (et `/dependencies`), qui sérialise l'entité `ChainStep`. Chaque étape y porte maintenant `"x"` et `"y"` (nombre ou `null`). Mêmes champs dans `chainStep` de chaque run de `GET /productions/{id}/runs`. Anciens clients : deux champs en plus, ignorables. Aucun nouvel endpoint.

**Étape retirée** : sa position reste en base mais n'est **jamais renvoyée** (`x` et `y` valent `null`, même avec `includeRetired=true`) : son emplacement a pu être réoccupé depuis, et les lectures de conception ignorent déjà les étapes retirées. Le front place automatiquement une étape retirée affichée dans un ancien graphe de production.

### 2.3 Schéma (migration `V10__placement.sql`)

`chain_step.pos_x` et `pos_y` : `DOUBLE PRECISION` nullables (`NULL` = « pas de position, le front place automatiquement »), plus une contrainte `CHECK` : les deux nulles ou les deux dans [-100 000 ; 100 000] (rejette aussi NaN et l'infini). Compatible H2 (`MODE=PostgreSQL`) et PostgreSQL.

## 3. Publication de simples déplacements

### 3.1 Définition

Une publication est un **déplacement seul** quand, vérifié **avant toute écriture** par lecture de l'état courant :

1. le corps ne porte aucune section (`triggers`, `variables`, `alertRule` absents) ;
2. il désigne exactement les étapes actives de la chaîne (aucune nouvelle, aucune retirée ni supprimée), chacune avec le même nom et le même job (job désigné tel quel, ou champs identiques à l'existant ; ni modification, ni duplication, ni création) ;
3. ses liens sont exactement les liens actifs, mêmes conditions ;
4. au moins une étape change réellement de position (nouvelle valeur différente de l'ancienne, ou ancienne valeur `NULL`).

Tout le reste est une publication normale. En particulier : **publication mixte** (contenu + positions) = règles normales ; **publication sans aucun changement** (positions identiques) = règles normales, donc refusée pendant une production comme aujourd'hui (aucun changement de comportement pour les clients existants) ; une section présente suffit à rendre la publication normale, même identique à l'état publié. L'ordre des étapes dans le corps (`orderHint`) n'est pas un contenu : le moteur ne le lit qu'à la création des runs.

### 3.2 Effets d'un déplacement seul

| | Publication normale | Déplacement seul |
|---|---|---|
| Production `PENDING`/`RUNNING` de la chaîne | 409 | **acceptée** : le moteur ne lit jamais les positions |
| Verrou de version | CAS + incrément de `chain.version` | **identique** (CAS + incrément) |
| `chain_version` (instantané) | une ligne | **aucune** |
| Audit | `PUBLISH_CHAIN_DESIGN` | **`MOVE_CHAIN_STEPS`** |
| Transaction, verrou ligne `chain` d'abord, validation avant écriture | oui | oui |

**Choix 1 — la version bouge.** `chain.version` est le compteur de toute modification de ce qui est rattaché à la chaîne (règle 2 du projet) : si un déplacement ne le bougeait pas, un éditeur ouvert en version N publierait ensuite des positions périmées par-dessus celles d'un collègue, sans 409. Deux déplacements simultanés depuis la même version : **un seul passe, l'autre reçoit 409** « modifiée ailleurs » (pas de dernier gagnant : il écraserait en silence une disposition qu'on n'a pas vue).

**Choix 2 — pas d'instantané.** Un instantané `chain_version` = « version de conception » (liste, comparaison, retour arrière, mise en production de l'approche C). Un déplacement n'en est pas une : il polluerait la liste de versions avec chaque dépôt de boîte. Conséquence : les numéros de `chain_version` ont des trous, comme avec les écrans hérités qui bumpent sans instantané ; le dernier instantané garde la disposition qu'il a figée. `versionAvant`/`versionApres` de l'audit désignent le compteur `chain.version`, pas forcément une ligne `chain_version`.

**Choix 3 — l'audit.** Action `MOVE_CHAIN_STEPS`, cible `chain <id>` (règle 5), `details` JSON `{"versionAvant", "versionApres", "changes":[…], "comment"?}`. Un libellé par étape : `étape déplacée : A (12 ; 40 → 120 ; 80)` ou `étape placée : A (120 ; 80)` (première position). Bornée à 200 libellés comme la publication. Le commentaire de version, qui n'a pas d'instantané où aller, est recopié dans `details` s'il est fourni.

**Garde-fou.** Si la classification « déplacement seul » est vraie mais que l'application constate un changement de contenu (incohérence entre classification et applicateur), la transaction est annulée (500) : on ne publie jamais du contenu sans la garde 409.

### 3.3 Publication mixte

Une seule entrée `PUBLISH_CHAIN_DESIGN` ; `changes` liste d'abord les changements de contenu, puis les déplacements (`étape déplacée : …`). Une étape créée avec sa position n'a pas de libellé de déplacement en plus de `étape ajoutée`.

## 4. Instantané

Chaque étape de l'instantané `chain_version.snapshot` porte `"x"` et `"y"` (toujours présents, `null` sans position) : un futur retour arrière restaure aussi la disposition. Le déterminisme octet pour octet est conservé. Les étapes retirées n'y figurent pas (comme avant).

## 5. Ordre des gardes de `ChainDesignService.publish`

Chargement, droits, 400 version/commentaire, CAS de version (409), puis : sans production en cours, comme avant ; avec une production en cours, le corps est d'abord classé (une section présente = refus immédiat 409 comme avant ; sinon validation des étapes, lectures seules) et refusé en 409 sauf déplacement seul. Priorité conservée : avec une production en cours, un corps invalide ou non déplaçant donne 409 avant 400. Puis validation des sections (400), garde des jobs partagés, application, et selon le cas instantané + `PUBLISH_CHAIN_DESIGN` ou `MOVE_CHAIN_STEPS`.

## 6. Limites assumées

- Pas de remise à `NULL` ni de lecture groupée dédiée (`GET /chains/{id}/design`) : inutiles pour l'éditeur.
- Une position n'est pas versionnée par étape : elle appartient à l'état courant ; l'historique de disposition tient dans l'audit.
- Pas de contrôle de chevauchement ni de grille : le serveur ne connaît pas la taille des cartes.
- Les écrans hérités (`POST/PUT /steps`) ne lisent ni n'écrivent les positions.
