# Page « Runs » : liste en temps réel et statistiques

Date : 2026-11-18. Statut : conception à valider. Dépôts : back `spring-boot/APP0000`, front `nodejs/APP0000-UI`.

## 1. Intention

L'utilisateur veut **voir les runs en temps réel** et disposer du **plus de statistiques et de filtres possible** sur
eux, dans l'application (pas seulement dans Grafana). Aujourd'hui il n'existe aucune liste de runs transverse : seulement
les runs d'une production (`GET /productions/{id}/runs`), les compteurs d'exploitation et les métriques Prometheus (retard
de démarrage). Contexte de charge : 800 chaînes CYCLIC à 15 s, ~13 000 runs/min, ~500 000 runs en base après la purge de
la charge (90 jours de rétention hors charge).

Décisions de l'utilisateur (conversation du 2026-11-18) :
- **profondeur : toute la rétention** (statistiques sur 90 jours, pas seulement 24 h) ;
- **temps réel : tout se met à jour** (compteurs, graphiques et liste, par lots d'au plus 1 à 2 s, bouton Pause) ;
- **emplacement : nouveau panneau « Runs »** dans le menu latéral, rubrique Exploitation ;
- **approche A : agrégats précalculés + liste directe** (voir §3).

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs :
- liste filtrable et paginée de tous les runs, ouverte sur la production / les logs d'un run ;
- statistiques (indicateurs, séries temporelles, répartitions, classements, histogrammes) sur toute période de la
  rétention, filtrables ;
- mise à jour automatique de la page sans action, sous la charge actuelle ;
- mêmes droits que les productions (lecture par application / environnement / chaîne).

Non-objectifs : export CSV/Excel, alertes ou seuils configurables depuis la page, édition d'un run depuis la liste
(les actions existantes restent sur la production), graphiques comparant deux périodes.

Anti-objectifs (échec même si « ça marche ») :
- la page ralentit le moteur : aucune requête lourde sur `run` à chaque rafraîchissement temps réel ;
- un rafraîchissement par run (flux de `RUN_UPDATED` consommé tel quel) : illisible et coûteux à 13 000 runs/min ;
- des statistiques qui divergent visiblement de la liste pour une même période et les mêmes filtres (hors approximation
  documentée des centiles).

## 3. Approches

- **A. Agrégats précalculés + liste directe — retenue.** Cumuls incrémentaux (minute, heure, jour) avec histogrammes de
  durée et de retard ; la liste lit `run` par index et curseur. Statistiques sur 90 jours en < 100 ms, temps réel bon
  marché. Coûts : centiles approchés à la tranche d'histogramme, trois tables et un calcul de fond, index à créer.
- B. Tout calculé à la volée sur `run` (centiles exacts) : plusieurs secondes sur 90 jours, à chaque rafraîchissement et
  pour chaque utilisateur ; incompatible avec « toute la rétention » + « tout se met à jour ».
- C. Statistiques dans Grafana, l'UI ne fait que la liste : filtres limités aux étiquettes Prometheus, statistiques hors
  de l'application, pas de lien statistique → runs ; contraire à la demande.

## 4. Conception

### 4.1 Données

**Retard de démarrage persisté.** `run.retard_ms` (BIGINT, nul si non mesuré) : le retard déjà calculé par
`MetriquesSla` (éligibilité = heure prévue ou fin du prédécesseur, puis acquisition des jetons ; hors reprises). Écrit
par lots (une mise à jour JDBC groupée par seconde au plus) depuis le fil `sla-mesure`, jamais dans la transaction de
démarrage. Sert à la liste (filtre « retard ≥ ») et aux agrégats.

**Index.** `run(started_at)` pour la liste (curseur `started_at desc, id desc`). Création sans bloquer les écritures sous
PostgreSQL (`CREATE INDEX CONCURRENTLY`, migration hors transaction) ; H2 (tests) : index ordinaire. `idx_run_ended_at`
existe déjà (agrégation).

**Tables d'agrégats.** Une ligne par (tranche de temps, dimensions). Mesures communes :
`nb` (runs terminés), `nb_ok`, `nb_ko`, `nb_saute` (SKIPPED), `nb_arrete` (ABORTED), `nb_relances` (attempt > 1),
`somme_duree_ms`, `max_duree_ms`, `nb_retard` (runs avec `retard_ms`), `somme_retard_ms`, `max_retard_ms`, et deux
histogrammes en colonnes (`d01`…`d12`, `r01`…`r12`, nombres par tranche ; pas de tableau SQL, pour rester compatible
H2/PostgreSQL) :
- durée (s) : ≤0,1 · 0,5 · 1 · 2 · 5 · 10 · 30 · 60 · 300 · 900 · 3600 · +∞
- retard (s) : ≤0,05 · 0,1 · 0,25 · 0,5 · 1 · 2 · 5 · 10 · 30 · 60 · 300 · +∞

| Table | Tranche | Dimensions | Conservation |
|---|---|---|---|
| `run_stat_minute` | minute | chaîne, type de job, statut final | 48 h |
| `run_stat_heure` | heure | chaîne, job, type, agent, instance, statut | 14 jours |
| `run_stat_jour` | jour (fuseau `scheduler.timezone`) | chaîne, job, type, agent, instance, statut | 400 jours |

La chaîne porte l'application et l'environnement (jointure à la lecture) : les filtres et les droits par application,
environnement ou chaîne s'appliquent aux agrégats comme aux runs. Les démarrages par minute (`nb_demarres`, selon
`started_at`) sont aussi cumulés dans `run_stat_minute` pour la courbe de débit.

**Instant d'enregistrement de la fin.** `run.fin_enregistree_le` (TIMESTAMP, indexé) : heure du serveur posée dans le
même `UPDATE` que la transition vers un statut terminal (DONE_OK, DONE_KO, SKIPPED, ABORTED), remise à nul quand le run
redevient actif (rerun, reprise). Le cumul ne suit pas `ended_at` : la fin d'un run AGENT peut être datée dans le passé
(heure corrigée de l'agent, résultat rejoué à la reconnexion) et passerait derrière le filigrane ; et SKIPPED / ABORTED
n'ont pas toujours d'`ended_at`. *(Choix du constructeur-relecteur, voir §8.)*

**Calcul incrémental (`CumulRuns`).** Sur l'instance qui détient le lease moteur (une seule écrit), toutes les 10 s :
runs devenus terminaux dans `]filigrane, maintenant − 5 s]` selon `fin_enregistree_le`, regroupés en mémoire et
ajoutés par `UPDATE … SET nb = nb + ?` / `INSERT` si absent (upsert portable : mise à jour puis insertion des absents).
Le filigrane est persistant (table `run_stat_filigrane`, une ligne par mesure) et avance dans la même transaction que les
cumuls : pas de double comptage après un redémarrage ou un changement de leader. Un run relancé (rerun) qui se termine à
nouveau est compté à nouveau (chaque exécution compte). Les tables heure → jour sont alimentées en même temps (même
lot), pas par un second passage. La purge de rétention et le CronJob `purge-charge` (2 h) suppriment des runs bien après
leur cumul (quelques secondes) : les statistiques survivent à la purge des runs. La tranche (minute, heure, jour) d'un
run terminé est celle de son `ended_at` (sinon `fin_enregistree_le`).

**Historique existant.** Au premier passage (filigrane absent), les runs terminaux déjà en base sont cumulés par lots de
50 000 (selon `ended_at`, `fin_enregistree_le` étant nul pour eux), puis le filigrane passe sur `fin_enregistree_le`.

### 4.2 API (back)

Droits : `PRODUCTION:READ`, filtré par les portées lisibles (`*`, application, `ENV:<code>`, `APP:<id de chaîne>`),
comme `/productions`. Double préfixe `/api/v1/runs` et `/api/runs`.

**Filtres communs** (paramètres de requête, listes séparées par des virgules) : `du`, `au` (instants ; défaut : dernière
heure), `statuts`, `types`, `applications`, `environnements`, `chaines`, `jobs`, `agents`, `instances`.
Filtres **de la liste seulement** (pas dans les agrégats) : `codeSortie`, `tentativesMin`, `dureeMin`, `dureeMax`,
`retardMin`, `texte` (nom de job ou de chaîne ; `detailsTexte` : recherche dans les détails/erreurs, limitée à 7 jours
de période), `forces` (forcé OK), `orphelins` (motif de réconciliation). La page signale quand des filtres de liste
seule sont actifs : « statistiques calculées sans ces filtres ».

- `GET /runs` : liste, tri `started_at desc` (ou `ended_at`, `duree`, `retard`), `taille` ≤ 200, curseur opaque
  (`suivant`). Une ligne : id, production, chaîne, application, environnement, job, type, statut, tentative, début, fin,
  durée, retard, code de sortie, agent, instance, extrait des détails (200 caractères).
- `GET /runs/statistiques` : un seul appel pour toute la page :
  - indicateurs : total, OK, KO, sautés, arrêtés, taux de succès, relances, durée moyenne/p50/p95/p99/max, retard
    moyen/p50/p95/p99/max, débit moyen (runs/min) ;
  - **en cours** (lecture directe, statuts PENDING/RUNNING/WAITING, par index) : en attente, en cours, par type, par
    agent, par instance, plus ancien run en cours ;
  - séries : pas choisi selon la période (minute ≤ 6 h, heure ≤ 14 jours, jour au-delà) — terminés par statut,
    démarrés, durée p50/p95, retard p50/p95 par pas ;
  - répartitions : par statut, type, application, environnement, agent, instance ;
  - classements (10) : jobs les plus longs (p95), les plus en échec (nb KO, taux), les plus lents à démarrer (retard p95),
    les plus fréquents ; chaînes les plus en échec ;
  - histogrammes de durée et de retard (12 tranches).
  Centiles calculés depuis les histogrammes par interpolation dans la tranche (approximation documentée dans l'UI :
  « ≈ »). Les bornes de la période sont alignées sur la tranche de la table choisie.
- Temps réel : nouvel indice **`RUNS_UPDATED`** (`{"type","ts"}`), diffusé localement par chaque réplique (comme
  `INSTANCE_UPDATED` : pas d'outbox) au plus toutes les 2 s, quand le filigrane des cumuls a avancé ou que le nombre de
  runs en cours a changé. Même filtre d'accès que les productions sans application (`*`) ou par portée : simple indice,
  la relecture REST applique les droits.

### 4.3 Page (front)

Panneau **« Runs »** (rubrique Exploitation du menu latéral, adresse de panneau `runs`), sections de haut en bas :

```
┌ Filtres ─────────────────────────────────────────────────────────────────────────┐
│ [Dernière heure ▾] du … au …   Statut [OK KO …]  Type [SHELL AGENT …]           │
│ Application ▾ Environnement ▾ Chaîne ▾ Job ▾ Agent ▾ Instance ▾   [+ Avancés]    │
│ Avancés : code de sortie · tentatives ≥ · durée entre · retard ≥ · texte · forcés │
│ ● Temps réel  [Pause]                     Mis à jour à 12:04:31                   │
└──────────────────────────────────────────────────────────────────────────────────┘
 Total 812 340 │ Succès 99,2 % │ KO 6 120 │ En cours 230 │ Durée p95 ≈ 9,1 s │ Retard p95 ≈ 0,7 s
 [Débit par minute, empilé par statut ───────────────]  [Durée p50/p95 ─────] [Retard p50/p95 ──]
 [Répartition statut] [type] [agent] [instance]   [Histogramme durée] [Histogramme retard]
 [Top jobs longs] [Top jobs en échec] [Top retards] [Top fréquents] [Top chaînes en échec]
 ┌ Runs ─────────────────────────────────────────────────────────────────────────────┐
 │ Début  Chaîne  Job  Type  Statut  Tent.  Durée  Retard  Code  Agent  Instance  … │
 │ … (pagination par « Plus de runs », colonnes choisissables)                        │
 └───────────────────────────────────────────────────────────────────────────────────┘
```

- Périodes prêtes : 15 min, 1 h, 6 h, 24 h, 7 j, 30 j, 90 j, personnalisée. Filtres reflétés dans l'adresse (lien
  partageable, retour arrière).
- Cliquer une barre, une part ou une ligne de classement **ajoute le filtre** correspondant (ex. clic sur « KO » →
  statut = KO ; sur un job du top → job = …).
- Temps réel : sur `RUNS_UPDATED`, relecture des statistiques et de la première page de la liste (une à la fois) ;
  **Pause** fige la page ; quitter la première page de la liste fige la liste (pas les indicateurs). Repli : relecture
  toutes les 10 s si le WebSocket est indisponible.
- Clic sur un run : ouvre sa production (panneau existant) sur l'étape ; menu contextuel existant des runs.
- Graphiques en **SVG maison** (pas de bibliothèque de graphiques dans le front aujourd'hui ; la frise est déjà en SVG),
  thème clair/sombre de l'application, couleurs de statut existantes, légendes et valeurs lisibles sans la couleur
  (accessibilité). Le skill `ui-ux-pro-max` est chargé avant de coder.

## 5. Contraintes

- SQL compatible H2 (`MODE=PostgreSQL`) et PostgreSQL ; schéma par migrations Flyway uniquement.
- Une seule instance écrit les cumuls (lease) ; lecture par toutes.
- Aucune écriture d'état de run hors `RunStateService` (le retard est une mesure, écrite à part, jamais un état).
- Coût visé : `GET /runs/statistiques` < 200 ms sur 90 jours ; `GET /runs` < 200 ms par page ; cumuls < 1 s par passage
  de 10 s sous 13 000 runs/min.

## 6. Découpage

1. Back : `retard_ms` (écriture par lots), index `started_at`, tables d'agrégats, `CumulRuns`, purge des agrégats.
2. Back : `GET /runs` (filtres, droits, curseur) et `GET /runs/statistiques`, indice `RUNS_UPDATED`.
3. Front : panneau Runs (filtres, liste, temps réel), puis statistiques et graphiques.

Une PR back (1 + 2) et une PR front, sauf si la taille impose de couper.

## 7. Laissé au constructeur

Noms exacts des colonnes et des classes, forme du curseur, choix des requêtes SQL d'agrégation, mise en page fine des
graphiques, nombre de lignes par page par défaut (50), tolérances de test.

## 8. Choix faits à la relecture (à vérifier en lisant)

- Filigrane sur `fin_enregistree_le` (heure serveur de la transition terminale) plutôt que `ended_at` : fins datées dans
  le passé (agents) et runs sautés/arrêtés sans `ended_at` sinon perdus.
- Rattrapage de l'historique au premier passage, par lots, pour que les 90 jours aient des statistiques dès le
  déploiement.
- Écriture des cumuls sous verrou de la ligne de filigrane (`SELECT … FOR UPDATE`) : un changement de leader pendant un
  passage ne compte rien deux fois.
- `RUNS_UPDATED` livré à toute session (indice sans donnée) ; les droits s'appliquent à la relecture REST.
