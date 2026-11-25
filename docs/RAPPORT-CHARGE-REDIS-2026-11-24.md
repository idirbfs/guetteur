# Rapport de charge — moteur Redis (2026-11-24)

Matériel : 2 répliques de l'application, 1 Redis dédié (`redis-moteur-0`, AOF, sans réplication), PostgreSQL, nœud master 8 vCPU.
Jeu : ~2 300 déclencheurs CYCLIC (60–300 s), jobs SIMULE de 30 s ± 10 s, 2 % d'échec.

| Étape | prise-ms | prise-lot | evaluation-threads | Fins/min | Retard de démarrage p95 |
|---|---|---|---|---|---|
| Référence moteur `postgres` (même jeu) | — | — | — | 13 000 – 19 000 | — |
| Redis, avant #237 | 100 | 50 | 1 | 5 000 – 7 800 | 0,1 – 0,5 s (non saturé) |
| Redis, #237 (pipeline `runs()`, évaluation parallèle), état propre | 100 | 50 | 8 | 17 000 | 29 s (arriéré au redémarrage) |
| + prise rapide | 10 | 200 | 8 | 25 600 | 8,5 s |
| + évaluation | 10 | 200 | 32 | 24 000, file vidée | 6,7 s (arriéré résiduel) |

| #237 + compteurs O(1) + durées prévues par l'archive (`p237c`) | 10 | 200 | 32 | 28 800 (20 min, stable) | 0,36 s, 0 dépassement |
| + lancement parallèle, 16 fils (`p237d`) | 10 | 200 | 32 | 31 000 | p99 0,25 s, pic de file 167 (843 avant) |
| Charge doublée (4 583 déclencheurs CYCLIC, 31 800 runs en vol), `p237e` | 10 | 200 | 32 | 43 000 – 45 000 | p99 0,8 – 2,4 s, pic de file 1 765 |

## Constats
- Le débit Redis atteint ~1,3 à 1,9 fois la référence postgres sur ce jeu ; **le doublement n'est pas démontré** : une fois l'arriéré vidé, le débit est limité par la demande du jeu (productions créées), pas par le moteur (CPU app ~2 cœurs sur 8, Redis ~0,5).
- Gains de #237 : lectures `runs()` en pipeline, évaluation parallèle, ancien ordonnanceur inerte en mode `redis`.
- Défaut à traiter (lot 14) : après un redémarrage, des runs `RUNNING` d'instances mortes en mode poll (SIMULE) restent bloqués plusieurs heures ; ni le balayage des orphelins (`tientUnThread` faux) ni l'échéance de timeout ne les concluent. Les mesures ont donc été faites sur un Redis vidé avant chaque essai.
- Un arriéré de productions PENDING/RUNNING dans PostgreSQL (campagnes précédentes) faisait ignorer les créneaux des chaînes : purgé (environnements de charge uniquement).

## Doublement de la charge (jeu CH5 + CH6, +4 000 applications)
- Runs en vol : 15 500 -> 31 800 (le jeu a bien doublé) ; débit : 31 000 -> 45 000 fins/min (x1,45) ; soit 2,4 à 3,5 fois la référence `postgres` (13 000 – 19 000) sur le jeu de départ.
- **Plafond : Redis.** Un seul thread, 124 000 – 143 000 ops/s (~735 démarrages/s, ~170 commandes par run), CPU app 3 cœurs sur 8, postgres ~1,1. Leviers suivants : moins de commandes par run (`runs()` = 57 % des appels, des `HGETALL`), puis plusieurs instances Redis (clés `{p<id>}` déjà en hash tags).
- Défauts de performance trouvés par la mesure : `lire-productions.lua` (toutes les productions actives, ~1 s de Redis bloqué par lecture) appelé à chaque fin de run (durée prévue) et toutes les 5 s (métriques) ; `SCAN` du keyspace pour retrouver les index `enCours:*` ; lancement des runs en série (3 lectures postgres par run).
- Les durées prévues (mode redis) ne lisent plus que l'archive ; les métriques `scheduler_runs_en_cours` ne donnent plus que PENDING par type et RUNNING sous `type=TOUS`.

## Suite
Générer un jeu plus dense (`seed_simule.py generer … --duree-ms --cycle-min --cycle-max`) pour saturer le moteur et chercher le plafond réel.
