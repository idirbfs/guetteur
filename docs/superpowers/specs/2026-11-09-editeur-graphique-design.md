# Éditeur graphique de conception des chaînes (back APP0000 + front APP0000-UI)

Date : 2026-11-09 · Statut : à approuver · Suite directe de `2026-11-08-exploitation-design.md` (qui l'avait listé en « projet suivant »)

## 1. Intention et pourquoi

Aujourd'hui, concevoir un ordonnancement oblige à passer par quatre écrans à tableaux (Jobs, Chaînes, Déclencheurs, Variables) et des listes déroulantes. Le demandeur les juge peu « user friendly » : on ne voit pas la forme de la chaîne pendant qu'on la construit, et il faut quitter l'écran dès qu'il manque un job.

Objectif : une **fenêtre graphique de conception** où l'on crée un ordonnancement complet — étapes, jobs, dépendances avec leur condition, déclencheur, variables, alertes — en dessinant, puis où l'on **publie** le tout d'un coup. Chaque publication est **tracée dans l'audit** : qui a fait quoi dans la conception.

Le graphe de production (exploitation) existe déjà en lecture seule ; l'éditeur en reprend la forme mais sert à concevoir, pas à suivre une exécution.

## 2. Périmètre

Décidé par le demandeur : périmètre « tout dans la fenêtre » (étapes + jobs + dépendances + déclencheur + variables + alertes), disposition **B** (graphe plein écran, tiroirs à la demande), approche **B** puis **C** plus tard (voir §4).

Livraison en trois tranches, chacune utilisable seule :

- **E0 — Back : publication atomique.** Endpoint unique de publication pour étapes, jobs et dépendances ; retrait d'étape sans suppression ; numéro de version de la chaîne et **instantané figé de chaque version publiée** (voir §6, point 15) ; refus si une production est en cours ; audit détaillé ; audit aussi des écrans CRUD existants.
- **E1 — Front : l'éditeur.** Graphe, ajout d'étapes et de jobs, liens, tiroir de propriétés, brouillon local, annuler/rétablir, publier/abandonner.
- **E2 — Déclencheur, variables, alertes dans l'éditeur + onglet Historique.** Le même endpoint de publication est étendu à ces sections.

### Hors périmètre

- **Versionnage et mise en production d'une version (approche C)** : brouillons côté serveur, liste et comparaison des versions, retour arrière, et « mise en production » d'une version. Prévus **après**, sans refonte : E0 laisse la place nécessaire (§6, point 15) mais ne construit ni écran de versions ni activation.
- Édition à plusieurs en temps réel.
- Agents d'exécution distants (gelés), sécurité et rôles (projet à part, préalable à tout client).
- Modifier un job utilisé par une production en cours d'exécution (voir §6, point 6).

### Anti-objectifs (échec même si tout « marche »)

- Une publication appliquée à moitié (chaîne dans un état incohérent).
- Une modification de conception sans trace dans l'audit, y compris via les anciens écrans.
- Modifier une chaîne pendant qu'elle s'exécute et en changer le déroulement en cours de route.
- Modifier sans le savoir un job partagé par d'autres chaînes.
- Perdre l'historique d'une étape déjà exécutée.

## 3. Contraintes

- Back : Java 21, Spring Boot 3.4, PostgreSQL + Flyway (migration `V<n>` ; au moment de l'écriture V6 et V7 sont pris, la prochaine libre est **V8**, à re-vérifier), SQL compatible H2 et PostgreSQL, double mapping `/api/v1` + `/api`, documentation et messages en français, TDD.
- Front : dépôt séparé, Angular 21, dagre pour la disposition, SVG rendu par Angular, **pas de bibliothèque d'interface ni de graphes lourde**, charte sombre/claire par variables CSS.
- Sécurité : état actuel assumé (API ouverte). L'auteur d'audit vient de l'en-tête `X-Operator` : il est **déclaratif** tant que la sécurité n'est pas activée. Les nouvelles routes appellent `AppAuth` comme les existantes.
- Constat dans le code : le moteur **relit les dépendances en direct** à chaque avancement (`RunScheduler`), alors qu'une production copie les étapes en runs à sa création (`TriggerScheduler`). Un run garde une clé étrangère vers son étape (`run.chain_step_id`).

## 4. Approches envisagées

| | Approche | Verdict |
|---|---|---|
| A | Le front rejoue les appels existants (étape par étape) au clic sur « Publier » | Écartée : non atomique, audit éparpillé |
| **B** | **Un endpoint de publication atomique : état voulu envoyé en bloc, comparé à l'existant et appliqué dans une seule transaction, une entrée d'audit par publication** | **Retenue**. Brouillon dans le navigateur |
| C | Brouillons et versions stockés côté serveur (reprise depuis un autre poste, comparaison, retour arrière) | **Plus tard**, en s'appuyant sur B |

## 5. Décisions prises (par le demandeur)

1. Périmètre « tout » (étapes, jobs, dépendances, déclencheur, variables, alertes).
2. Disposition **B** : graphe plein écran, barre d'outils flottante (étape, déclencheur, annuler/rétablir, réglages de la chaîne, historique), tiroir de droite pour l'élément sélectionné.
3. Aspect : celui du graphe d'exploitation (cartes arrondies, fond teinté, flèches, mêmes dimensions) mais avec des **couleurs de conception**, jamais les couleurs d'état.
4. Approche B maintenant, C ensuite.
5. Chaque publication est inscrite dans l'audit : qui a fait quoi.

## 6. Choix de conception (mes appels — à corriger si besoin)

1. **Teintes** : par type de job — SHELL indigo `#7c83f0`, HTTP rose `#e06fa8`, K8S_JOB sable `#c99a6b`. La condition d'un lien se lit au **style du trait** (plein = succès, pointillé + étiquette « si échec », points = toujours), pas à sa couleur. Le bleu clair d'accent ne sert qu'à la sélection. Un point lilas marque « modifié non publié ». Étape sans job : contour en pointillé, bloque « Publier ».
2. **Brouillon et publication** : rien n'est enregistré avant « Publier » ; le brouillon vit dans le navigateur (`localStorage`), avec annuler/rétablir. « Publier » envoie l'état voulu en un seul appel ; « Abandonner » revient à l'état publié.
3. **Endpoint** : `PUT /chains/{id}/design` (double mapping). Corps : numéro de `version` attendu + état voulu (étapes, jobs créés ou modifiés, dépendances), les éléments nouveaux étant désignés par une référence temporaire (`ref`) résolue par le back. En E2 le corps s'étend aux sections déclencheur, variables, alertes. Schéma exact à la charge du réalisateur, mais l'endpoint doit **valider tout** (cycles, auto-dépendances, jobs inexistants, noms en doublon, variables invalides) avant d'écrire quoi que ce soit.
4. **Version de la chaîne** : colonne `version` incrémentée à chaque publication ; une publication avec une version périmée est refusée (409, « la chaîne a été modifiée ailleurs ») au lieu d'écraser en silence.
5. **Étapes déjà exécutées** : une étape qui a des runs n'est jamais supprimée physiquement ; elle est **retirée** (colonne `retired` sur `chain_step`, migration), disparaît de l'éditeur et n'est plus copiée dans les nouvelles productions. Une étape sans historique est supprimée normalement. Les **dépendances d'une étape retirée sont conservées** (pour que le graphe des anciennes productions garde ses liens) mais **ignorées par le moteur** : sans cela, un prérequis sans run ferait attendre l'aval indéfiniment (`NOT_YET`, constaté dans `RunScheduler.evaluateDependencies`). Le nom d'une étape retirée peut être réutilisé (aucune contrainte d'unicité sur les noms d'étape ou de job n'existe aujourd'hui).
6. **Pas de publication pendant l'exécution** : refus (409, message clair) si une production de la chaîne est `PENDING` ou `RUNNING` (statuts non terminaux de `ProductionStatus`), car le moteur relit les dépendances en direct. La sortie est déjà offerte par les actions opérateur existantes (`POST /productions/{id}/abort`) : le message de refus nomme la production bloquante. Un job **partagé** est refusé de la même façon si une autre chaîne qui l'utilise a une production non terminale. Lever cette règle (appliquer à partir de la prochaine production) est un projet ultérieur.
7. **Jobs partagés** : le tiroir affiche « utilisé par N chaînes ». Modifier un job partagé demande un choix explicite : *modifier pour toutes les chaînes* ou *dupliquer pour cette étape* (nouveau job nommé « <nom> (copie) », numéroté si besoin). **Le back refuse (400) la modification d'un job utilisé par d'autres chaînes si le corps ne porte pas de confirmation explicite** : la garantie ne repose pas sur le front. Le détail d'audit liste les chaînes touchées.
8. **Audit** : une entrée par publication (`action = PUBLISH_CHAIN_DESIGN`, cible = la chaîne), `who` pris comme les actions opérateur existantes (`X-Operator`), `details` en JSON : version avant/après et liste lisible des changements (étape ajoutée/retirée/renommée, job modifié avec ancien et nouveau champ, lien ajouté/supprimé/changé de condition, déclencheur, variables — **valeur d'un secret jamais écrite**, seulement « modifié »). L'onglet **Historique** de l'éditeur lit l'audit filtré sur la chaîne.
9. **Liens** : un lien se tire du rond de droite d'une étape vers le rond de gauche d'une autre ; un cycle est refusé immédiatement dans l'éditeur (même règle que le back) ; un clic sur un lien ouvre le choix de condition.
10. **Pas de position persistée** *(remplacé le 2026-11-09 par le placement libre : voir `2026-11-09-placement-libre-design.md`)* : la disposition reste calculée par dagre à chaque affichage, comme en exploitation. Le concepteur ne déplace pas librement les cases dans cette version (à rouvrir si le besoin apparaît).
11. **Création d'une chaîne** : l'éditeur crée d'abord une chaîne vide avec l'endpoint existant (`POST /chains`, application + nom, version initiale 0), puis la conçoit via `PUT /chains/{id}/design`.
12. **Périmètre des sections** (vérifié dans le code) : une étape n'a que `name`, `job` et `orderHint` (l'ordre est déduit de la disposition, pas saisi) ; timeout, tentatives, délai entre tentatives et payload sont des champs du **job**. Les **variables** ont une portée application ou chaîne : l'éditeur ne gère que celles de la chaîne (portée `CHAIN`), les variables d'application restent sur leur écran. Les **alertes** sont une règle par chaîne. Un **déclencheur** cible une chaîne ou un job (`TargetType`) : l'éditeur gère les déclencheurs dont la cible est cette chaîne, plusieurs possibles.
13. **Audit des écrans existants** : actions `CREATE_`/`UPDATE_`/`DELETE_` + `JOB`, `CHAIN`, `STEP`, `DEPENDENCY`, `TRIGGER`, `VARIABLE`, même identité (`X-Operator`), `details` = résumé lisible (champ modifié, ancienne et nouvelle valeur ; secrets jamais en clair). Les lancements manuels et changements d'état des runs sont déjà audités par les actions opérateur. Les opérations sur étapes et dépendances de ces écrans **incrémentent aussi la version de la chaîne**, pour que le verrou de §6.4 ne soit pas contourné.
14. **Lectures et étapes retirées** : tous les points de lecture qui listent les étapes ou les dépendances d'une chaîne pour la conception (liste d'étapes, validation de cycle, écran Chaînes) **excluent** les étapes retirées ; le graphe d'une production passée les inclut via ses runs (`includeRetired`).
15. **Place réservée au versionnage et à la mise en production (demande du demandeur)** : chaque publication enregistre, dans une table `chain_version` (chaîne, numéro = `chain.version`, **instantané complet et immuable** de la conception — étapes, jobs référencés, dépendances, puis déclencheur/variables/alertes en E2 —, auteur, date, **commentaire de version** facultatif envoyé avec la publication, colonne `status` valant `PUBLISHED` pour l'instant). Les valeurs de secrets n'entrent **jamais** dans l'instantané (nom et indicateur « secret » seulement : un retour arrière devra les redemander). Les noms `/chains/{id}/versions` sont réservés pour la lecture ultérieure. L'audit renvoie au numéro de version. Rien d'autre n'est construit : pas d'écran de versions, pas de comparaison, pas d'activation. **Vocabulaire** : « version » = instantané numéroté et immuable ; la chaîne vivante est sa version courante.
16. **`job.enabled`** n'est pas affiché : le moteur ne le lit pas (même règle que la spec d'exploitation).

## 7. À la charge du réalisateur

Schéma exact du corps de `PUT /chains/{id}/design` et de sa réponse (dont les erreurs de validation par élément, pour les afficher sur la bonne case), format du JSON d'audit, structure des composants Angular, gestion du curseur et du glisser-lier au clavier et à la souris, accessibilité (navigation clavier, contrastes, libellés), textes en français, tests (back : H2 et Postgres embarqué ; front : Vitest), migration(s) V8 (`chain.version`, `chain_step.retired`) compatibles H2 et PostgreSQL.

## 8. Risques connus

- La refonte de `TriggerScheduler` pour ignorer les étapes retirées touche le chemin critique du moteur : tests de non-régression obligatoires (`EngineFlowTest`).
- Le brouillon dans `localStorage` est propre à un navigateur : l'avertir clairement ; la reprise depuis un autre poste est l'objet de l'approche C.
- L'auteur d'audit est déclaratif tant que la sécurité est désactivée : à rappeler dans l'écran Historique.
- **« Mise en production d'une version » non tranchée** : elle peut vouloir dire (a) activer sur la chaîne vivante une version déjà publiée (brouillon → publiée → active), ou (b) promouvoir une version d'un environnement à un autre (la table `environment` existe mais n'est reliée à rien aujourd'hui). Le choix se fait au moment de l'approche C ; l'instantané immuable de E0 sert aux deux.
- Périmètre « tout » volumineux : d'où les trois tranches ; E2 peut glisser sans bloquer E0 et E1.
- `chain_version.snapshot` contient le `taskPayload` des jobs en clair (nécessaire à un futur retour arrière) alors que l'audit le masque ; aucune route de lecture n'existe en E0 ; tout futur écran ou endpoint de versions (approche C) devra restreindre l'accès ou masquer les payloads.
- Les écrans CRUD hérités (étapes, dépendances) n'ont pas de garde « production en cours » : modifier un lien pendant une production en change le déroulement (le moteur relit les dépendances en direct). À trancher (garde 409 comme la publication).
