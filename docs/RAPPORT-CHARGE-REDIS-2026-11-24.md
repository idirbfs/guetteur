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

## Constats
- Le débit Redis atteint ~1,3 à 1,9 fois la référence postgres sur ce jeu ; **le doublement n'est pas démontré** : une fois l'arriéré vidé, le débit est limité par la demande du jeu (productions créées), pas par le moteur (CPU app ~2 cœurs sur 8, Redis ~0,5).
- Gains de #237 : lectures `runs()` en pipeline, évaluation parallèle, ancien ordonnanceur inerte en mode `redis`.
- Défaut à traiter (lot 14) : après un redémarrage, des runs `RUNNING` d'instances mortes en mode poll (SIMULE) restent bloqués plusieurs heures ; ni le balayage des orphelins (`tientUnThread` faux) ni l'échéance de timeout ne les concluent. Les mesures ont donc été faites sur un Redis vidé avant chaque essai.
- Un arriéré de productions PENDING/RUNNING dans PostgreSQL (campagnes précédentes) faisait ignorer les créneaux des chaînes : purgé (environnements de charge uniquement).

## Suite
Générer un jeu plus dense (`seed_simule.py generer … --duree-ms --cycle-min --cycle-max`) pour saturer le moteur et chercher le plafond réel.
