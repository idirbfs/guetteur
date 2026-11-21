# Rapport de campagne de charge — 2026-11-21

Ticket #132. Charge du **moteur** sans vrais jobs : jobs `SIMULE` (#127, #128), jeu de données généré par
`scripts/seed-100k/seed_simule.py` (#129). Le moteur, la base, le lease et le temps réel sont réels ; seule l'exécution
des jobs est simulée.

## Environnement

| Élément | Valeur |
|---|---|
| Cible | production `app0000` (choix du propriétaire), 2 répliques |
| Image | `f72b1416`, puis `785abf5a` (avec #141) |
| Réglages temporaires | `SCHEDULER_SIMULATION_ENABLED=true`, `SCHEDULER_SECURITY_ENABLED=false` (réseau local seulement, `kubectl set env`) |
| Réglages de la campagne (Deployment) | `worker-threads` 1000, `creation-threads` 400, `demarrage-threads` 400, Hikari 150 |
| Base | PostgreSQL 16 (`postgres-0`) |
| Nœuds | master 20 Gio, worker 9,3 Gio, worker-2 26 Gio (après homelab/terraform-proxmox#1) |

Jobs : durée 30 s ± 10 s (palier 1), puis 15 s ± 5 s ; 2 % d'échecs avec 1 retry ; 10 % en mode thread ; DAG en couches
avec portes ET, liens d'application (dépendantes) et sous-chaînes ; déclencheurs CYCLIC de 60 à 300 s, 20 % en CRON.

## Paliers

| Palier | Jobs (cumul) | Applications | Fins de runs / min | RUNNING simultanés | Tick p99 (rapide / créneaux / complet) | Retard de démarrage p95 | Hikari max |
|---|---|---|---|---|---|---|---|
| 1 | 5 000 | 100 | ~440 | 400–470 | 0,45 / 0,7 / 0,8 s | 0,5 s | 1 |
| 2 | 25 000 | 500 | 3 000–3 900 | ~2 000 | 1,8–2,3 / 2,3–3 / **aucun** | 2–7,7 s | 6 |
| 2 + #141 | 25 000 | 500 | 1 800–2 600 | ~1 700 | 1,8–2,4 / 2,1–2,7 / 2,9–5,7 s | 2,3–3,6 s | 4 |
| 3 | ~100 000 | 2 000 | 7 000–12 000 | 4 000–7 500 | 8–17 / 12–26 / 14–28 s | 9–17 s | **147 / 150** |

Sur les 3 h : **428 126 runs SIMULE terminés** (147 en échec définitif, attendu avec 2 % d'échecs et 1 retry), pic à
**10 953 fins par minute** ; jusqu'à 9 127 runs RUNNING et 83 044 runs WAITING. Base : 2,35 Go, 1 028 095 runs,
522 633 productions. Postgres : jusqu'à 2,6 cœurs et 4,7 Gio. Mémoire disponible des nœuds au plus bas : master 29 %,
worker-2 47 %, worker 67 %. Aucun gel de nœud, aucune alerte `Homelab*`.

## Défauts trouvés et corrigés

1. **#141, tick complet affamé (critique).** Au palier 2 : **0 tick complet en 10 min** (20 attendus). `Engine.tick()`
   abandonnait sur un verrou pris, et le runner repoussait quand même le suivant de 30 s ; l'avancement redemandé à chaque
   fin de run tenait le verrou en continu. Effet : plus de réconciliation des orphelins, plus de détection des
   dépassements. Correctif `ExclusionMoteur` (priorité au tick complet), PR #142, déployé. Vérifié en charge : 12 ticks
   complets en 6 min.
2. **#143, SIMULE mode thread orphelins après un crash.** Chaos : 73 runs en mode thread de l'instance tuée restés RUNNING
   15 min (seuil d'âge), car le type est sondé par poll. Correctif `RunExecutor.executionLocale(run)`, PR #144.

## Chaos : arrêt brutal de la réplique détentrice du lease (palier 3, 12:20 UTC)

`kubectl delete pod --grace-period=0 --force` du pod porteur.

- Lease repris par l'autre réplique en **moins de 11 s** (epoch 411061 → 411062), avancement continu.
- Une perte de lease spontanée a aussi eu lieu à 12:06 UTC, sous la charge du palier 3 : le **fencing a fonctionné**, les
  écritures de l'ancienne détentrice ont été refusées (`LeasePerdu … écriture refusée`).
- Invariants vérifiés en base après le chaos (lecture seule) :
  - 0 run SIMULE RUNNING depuis plus de 5 min (hors les 73 de #143) ;
  - 0 production terminée avec des runs non terminaux ;
  - 0 run avec plus de tentatives que permis (pas d'exécution en double) ;
  - les seules productions actives en double (même chaîne, même date) sont des applications **dépendantes** qui suivent
    les occurrences de leur source : comportement prévu.

## Limites observées

- **Une seule réplique fait avancer le moteur.** Au palier 3, une passe d'avancement prend 8 à 17 s (p99) et le tick
  complet 14 à 28 s, proches de `tick-ms` (30 s) : le retard de démarrage passe de 0,5 s à 9–17 s. La limite actuelle
  se situe vers **~10 000 fins de runs par minute** avec ~2 500 productions actives.
- **Pool Hikari presque épuisé : 147/150** au pic du palier 3. Les pools de la campagne (`creation-threads` et
  `demarrage-threads` à 400, plafonnés par `PoolsMoteur` à Hikari − 10 %) peuvent prendre tout le pool ; l'API risque
  alors d'attendre une connexion.
- **Cycles sautés en masse** (~6 000 en 13 min au palier 3) : attendu, les chaînes durent plus longtemps que leur période
  CYCLIC, et le moteur n'empile pas d'occurrences.
- Après les deux redémarrages du déploiement de #141, le débit du palier 2 est tombé de ~3 800 à ~2 000 fins par minute,
  car le tick complet repasse et prend sa part du verrou.

## Pistes

1. Mesurer, puis réduire, le coût d'une passe d'avancement à grand nombre de productions actives (requêtes par
   production, lots).
2. Borner `creation-threads` et `demarrage-threads` pour garder une réserve Hikari à l'API (ex. 50 % du pool), ou
   donner un pool séparé à l'API.
3. Ticket #145 : test instable `MoteurTempsReelTest` (délai de 30 s en suite complète).
4. `deploy.yaml` réécrit la politique ArgoCD en automatique (`prune`, `selfHeal`) à chaque déploiement : le `selfHeal` a
   réactivé la sécurité au milieu de la campagne. Décider du mode voulu.

## Fin de campagne

À faire après lecture du rapport :
- `python3 scripts/seed-100k/seed_simule.py nettoyer --prefixe CHARGE --interrompre`, puis pareil pour `CH2` et `CH3` ;
- `kubectl set env deployment/app -n app0000 SCHEDULER_SIMULATION_ENABLED- SCHEDULER_SECURITY_ENABLED-` (retour aux
  valeurs du manifeste : simulation coupée, sécurité active).
