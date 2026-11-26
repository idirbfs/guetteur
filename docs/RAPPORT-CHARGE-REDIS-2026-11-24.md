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

## Nuit du 2026-11-25 : pousser le moteur jusqu'à sa limite (jeu doublé deux fois, 9 117 déclencheurs CYCLIC)
Jeu : 4 583 -> 9 117 déclencheurs cycliques (CH7 à CH10), 4 répliques, ~80 000 à 138 000 runs en vol. Les goulots se sont succédé :

| # | Goulot (preuve) | Correctif | Effet |
|---|---|---|---|
| 1 | `GET /exploitation/compteurs` (écran du front) relisait toutes les productions actives à chaque appel : 10 threads HTTP sur `lire-productions.lua`, cycle du moteur 13 s, débit /5 | compteurs gardés 15 s, un calcul à la fois (`scheduler.moteur.compteurs-cache-ms`) | Redis libéré |
| 2 | Cardinalité : étiquette `chaine` sur 10 000 chaînes = 52 Mo de métriques par scrape, Prometheus `OOMKilled` en boucle | plafond `scheduler.metriques.chaines-max` (200, puis `chaine="autres"`) : 2,8 Mo | métriques de retour |
| 3 | Fil du moteur 41 % dans `configJob`/`besoins` (2 requêtes postgres par run démarré), 3 lectures par run dans `construire` | préchargement groupé (`SourceConfiguration.preparerLot`) | CPU postgres 2,7 -> 1,4 cœur |
| 4 | Cycle de 2,7 s : évaluation (500 productions max) puis prises en série | évaluation dans sa propre boucle (`scheduler.moteur.evaluation-separee`) | cycle 0,2 s, file `aEvaluer` ~0, p99 0,4 s |
| 5 | Un seul minuteur par réplique pour conclure les runs simulés | `scheduler.simulation.minuteurs` (8) | |
| 6 | Un seul fil `fins-par-lot` par réplique (100 % occupé, 4 allers-retours Redis par fin) : ~800 fins/s | `scheduler.fins-threads` (4) | |
| 7 | **Thread unique de Redis** : 205 commandes et 1,33 ms d'exécution par fin de run, soit ≤ 750 fins/s (45 000/min) ; 135 000 ops/s | — (voir ci-dessous) | plafond actuel |

Mesures de plateau : 41 000 – 49 000 fins/min avec 120 000 – 138 000 runs en vol (p99 de démarrage 0,4 – 0,7 s hors vagues), soit environ 2,4 à 3,5 fois la référence `postgres` (13 000 – 19 000) et 3 fois plus de runs en vol qu'au départ.

**Plafond : le thread de Redis.** Les scripts Lua (`EVALSHA`, 7,8 par fin) pèsent 74 % du temps d'exécution, surtout la relecture des ~50 runs de la production à chaque évaluation (`lire-productions.lua`, 128 `HGETALL` par fin). Les I/O threads (`--io-threads 4`) restent inactifs (0,00 cœur) : Redis ne les active qu'avec au moins 8 clients en écriture simultanée. Pour dépasser ~45 000 fins/min :
1. **Évaluation incrémentale** : n'évaluer que les successeurs du run terminé (lire leurs prérequis seulement) et tenir un compteur de runs non terminés dans la production ; vise 5 à 10 fois moins de lectures par fin.
2. **Répartition sur plusieurs Redis** : clés de production déjà en hash tags `{p<id>}` ; les files globales (`prets`, `aEvaluer`, `actives`, `echeances`, `prises`, `enCours:*`, `runProd`) devraient devenir par shard.

Incidents de la nuit (infra de test) : Prometheus tué par manque de mémoire (cardinalité, rejeu du WAL ; limite portée à 12 Gi temporairement) ; volume Redis en erreur d'E/S (`MISCONF`, master surchargé : pod recréé) ; pod évincé pour manque de mémoire sur le master (répliques réparties master / worker-2) ; registre Nexus plein puis agrandi.

## Évolution du débit, étape par étape (2026-11-25)
Les jeux changent en cours de route (2 300 puis 4 583 puis 9 117 déclencheurs CYCLIC) : voir la colonne « Jeu ».

| # | Étape | Jeu | Fins/min | Retard de démarrage p95 | Goulot suivant |
|---|---|---|---|---|---|
| 0 | Moteur `postgres` (référence) | 2 300 décl., jobs 30 s | 13 000 – 19 000 | n/m | PostgreSQL |
| 1 | Redis avant #237 (lots 4 à 13, #234) | idem | 5 000 – 7 800 | 0,1 – 0,5 s | `runs()` en série, évaluation à 1 fil |
| 2 | #237 : `runs()` en pipeline, évaluation parallèle (8) | idem | 17 000 | 29 s (arriéré) | prise trop lente |
| 3 | + prise 10 ms, lot 200 | idem | 25 600 | 8,5 s | évaluation |
| 4 | + 32 fils d'évaluation | idem | 24 000 | 6,7 s | scans, compteurs |
| 5 | + compteurs O(1), durées prévues par l'archive | idem | 28 800 | 0,36 s | lancement en série |
| 6 | + lancement parallèle (16) | idem | 31 000 | p99 0,25 s | demande du jeu |
| 7 | Charge ×2 (4 583 décl.) | ×2 | 43 000 – 45 000 | p99 0,8 – 2,4 s | thread de Redis |
| 8 | Nuit : jeu ×4 (9 117 décl.), évaluation séparée, 4 fils de fins, 8 minuteurs | ×4 | 41 000 – 49 000 | p99 0,4 – 0,7 s | Redis 1,33 ms/fin |
| 9 | Matin : image fautive (1 minuteur, 1 fil de fins), périodes ÷3 | demande ×3 | 40 000 – 60 000 | ~57 s (arriéré) | Redis saturé |
| 10 | #243 : évaluation conditionnelle, lectures groupées, caches de configuration, échéance retirée | 9 117 décl., 2 répliques | ≈ 80 000 | ≈ 0,05 s | boucle de prise |
| 11 | #244 : étalement des cycliques, 2 boucles de prise, moins de commandes par fin (périodes ×1,25) | idem | ≈ 95 000 | 0,05 – 0,2 s, pics 1 à 3 s | Redis ≈ 0,9 cœur |
| 12 | Même version, périodes d'origine | idem | ≈ 110 000 (max 120 000) | Redis saturé | thread de Redis |

Coût Redis par fin de run : ≈ 1 330 µs au début de la campagne, ≈ 1 060 µs après #243, ≈ 590 – 720 µs après #244.
Les lignes 10 à 12 sont des plateaux mesurés avant le redémarrage de la version fusionnée ; pics de 1 à 3 s à partir de 95 000 fins/min sans cause identifiée.

## Suite
Générer un jeu plus dense (`seed_simule.py generer … --duree-ms --cycle-min --cycle-max`) pour saturer le moteur et chercher le plafond réel.

## Répartition sur 2 Redis (2026-11-26, #247)
Jeu : 9 117 déclencheurs CYCLIC, jobs SIMULE 5 s ± 1,5 s, 2 répliques de l'application (≈ 5 cœurs), PostgreSQL ≈ 2,5 cœurs, Redis `redis-moteur-0/1` sur le nœud master. Image `shard2` (branche `feat/247-sharding-redis`).

| Configuration | Charge (périodes) | Fins/min | p95 démarrage | p99 | Redis (cœur / instance) | Ops/s (total) |
|---|---|---|---|---|---|---|
| N = 1 (image de la branche) | ×1,25 | 106 000 – 121 000 | 0,2 – 1,4 s | 0,25 – 1,7 s | 0,95 | ≈ 200 000 |
| N = 2 | ×1,25 | ≈ 115 000 | 0,05 s | 0,05 – 0,2 s | 0,61 – 0,62 | ≈ 200 000 |
| N = 2 | ×0,8 | 155 000 – 160 000 | 0,15 – 0,20 s | ≈ 0,25 s | 0,81 | ≈ 280 000 |
| N = 2 | ×0,6 | 140 000 – 168 000 (moyenne ≈ 155 000) | 0,4 – 0,75 s | 0,5 – 1 s | 0,85 – 0,87 | ≈ 290 000 |

- Répartition équilibrée : 631 435 et 629 459 clés sur les deux instances ; ≈ 100 000 commandes/s chacune à ×1,25.
- **Résultat : ≈ 155 000 fins/min à N = 2, soit ≈ ×1,35 le plafond de N = 1 (115 000) avec un p95 sous la seconde ; l'objectif de ×1,7 n'est pas atteint.** À ×0,6 le débit ne dépasse plus celui de ×0,8 : le système sature vers 155 000 – 160 000 fins/min alors que les deux Redis restent à 0,85 cœur, l'application à 2,2 – 2,8 cœurs par pod (limite 6, sans bridage), le pool Hikari à ≤ 10 connexions sur 150 et PostgreSQL à ≈ 2,5 cœurs : ce n'est ni un cœur Redis saturé ni l'application. Le coût par commande Redis est plus élevé qu'à N = 1 (≈ 6 µs contre ≈ 4,7 µs : deux threads Redis, l'application et PostgreSQL se partagent les cœurs du nœud master, 8 cœurs occupés sur 14 vCPU), et les cycles du moteur passent de ≈ 50 ms à 130 – 320 ms à ×0,6. Pistes : placer le second Redis sur un autre nœud, mesurer avec les threads de l'application (lancement, fins) augmentés, puis N = 3.
- Non mesuré : jobs avec ressources (charge du coordinateur), panne d'un shard, `RemiseDesRuns` de bout en bout à N = 2.
