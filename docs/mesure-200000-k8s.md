# Mesure sur le cluster : 200 200 contrôles par minute avec deux Guetteur

Date : 2026-12-11. Nœud `mbelfares` (16 cœurs, 16 Go, la machine de développement, qui héberge aussi une vingtaine d'autres
pods). Namespace jetable `guetteur-charge`, piloté par `outils/charge-k8s.sh demarrer 1820 2` (manifestes dans `k8s-charge/`).
Image `guetteur:c9984f46`, StatefulSet de deux réplicas, `paralleles=48` chacun, limites par pod : 10 cœurs et 5 Gi.

Configuration : `scripts/generer-config.py --applications 1820 --replicas 2`, soit 18 200 hôtes et 182 000 services, intervalle
d'une minute : 200 200 contrôles planifiés par minute. Chaque application (hôtes et parents) va entière sur un réplica par
`_REPLICA` : les applications impaires sur `guetteur-0`, les paires sur `guetteur-1`, soit 100 100 contrôles par minute chacun.
Chaque pod a ses propres cibles factices dans la boucle locale. PostgreSQL 17 et Redis 7 communs, dans le même namespace.

## Résultats (régime établi, une dizaine de fenêtres de 30 s)

| Mesure | `guetteur-0` | `guetteur-1` |
|---|---|---|
| Contrôles planifiés | 100 100 par minute | 100 100 par minute |
| Contrôles exécutés par fenêtre de 30 s | 49 950 à 50 330 | 50 000 à 50 190 |
| Créneaux sautés | 0 | 0 |
| Contrôles sans réponse | 0 | 0 |
| Retard p99 en régime établi | 1 à 25 ms (une fenêtre à 103 ms) | 1 à 17 ms (une fenêtre à 76 ms) |
| Durée moyenne d'un contrôle | 1 à 2 ms | 1 à 2 ms |
| CPU du pod, mesuré sur 60 s | 3,90 cœurs | 3,87 cœurs |
| Mémoire du conteneur `guetteur` | 1 940 Mo | 1 911 Mo |
| Ralentissements CPU (`nr_throttled`) | 0 | 0 |
| Redémarrages, zombies | 0, 0 | 0, 0 |
| Services à OK / WARNING / CRITICAL | 90 818 / 182 / 0 | 90 727 / 182 / 91 |

Total : 7,77 cœurs pour 200 200 contrôles par minute, contre 3,42 cœurs pour 100 100 (mesure précédente, un seul Guetteur) :
le coût par contrôle est le même, la charge se répartit bien. Les WARNING et CRITICAL sont ceux que le générateur plante
volontairement (applications multiples de 5 et de 20) ; aucun service inconnu.

Charge du nœud : 12 à 15,5 sur 16 pendant la mesure. Le premier relevé, juste après le démarrage (génération de la
configuration, 182 000 premiers résultats), a un p99 de 1,3 s ; le régime établi est atteint à la deuxième fenêtre.

## Réserves

- Le nœud est presque saturé (charge 12 à 15 sur 16 cœurs) : à 200 200 par minute sur cette machine, la marge est faible.
  Le test dit que le partage tient la charge ; il ne dit pas combien de contrôles de plus le nœud porterait.
- Les cibles restent dans la boucle locale de chaque pod (pas de latence réseau, pas de délai dépassé).
- Les deux pods tournent sur le même nœud : le gain réel d'un second réplica (réseau ou machine différents) n'est pas mesuré.
- Un premier essai a échoué au démarrage : le générateur faisait de `srv01` le parent de tous les hôtes d'une application,
  et le hash du nom les envoyait sur deux réplicas, ce que Guetteur refuse (`hôte … et son parent … : réplicas 0 et 1`).
  Le générateur pose maintenant `_REPLICA` par application (`--replicas`).

## Essai à 400 400 contrôles par minute (2 réplicas, même nœud) : échec de capacité

`outils/charge-k8s.sh demarrer 3640 2` : 36 400 hôtes, 364 000 services, 200 200 contrôles par minute et par réplica (limites
10 cœurs et 6 Gi par pod). Le nœud ne suit pas, et ce n'est pas Guetteur qui plafonne : 400 400 par minute demandent environ
15,5 cœurs (3,9 cœurs pour 100 100, mesuré) sur un nœud de 16 cœurs qui héberge aussi 18 autres pods.

| Fenêtre de 30 s | Exécutés par réplica (100 100 attendus) | En vol | Créneaux sautés | p99 du retard | Charge du nœud |
|---|---|---|---|---|---|
| 1 (démarrage) | 67 000 | 32 500 | 0 | 13 s | 16,5 |
| 2 | 72 700 | 60 000 | 0 | 24 s | 20,1 |
| 3 | 73 200 | 87 000 | 56 à 87 | 35 s | 23,6 |

- Débit plafonné à ~72 700 par fenêtre et par réplica (145 000 par minute pour les deux, contre 200 200 demandés) : le retard
  s'accumule, puis des créneaux sautent. Test arrêté après trois fenêtres.
- Pas de ralentissement CPU du cgroup (`nr_throttled` 0, limite de 10 cœurs non atteinte) : c'est le nœud entier qui est saturé.
  Mémoire : 3,6 Go par pod (pic au chargement de 364 000 services), 2,7 Go disponibles sur le nœud.
- Le Guetteur de production (namespace `guetteur`) est resté à 2/2 prêt pendant l'essai.
- Conclusion : 200 200 par minute est le maximum mesuré sur ce nœud. Au-delà, il faut des nœuds en plus (un réplica par
  machine), ce qui demande la confiance du registre sur ces nœuds.
