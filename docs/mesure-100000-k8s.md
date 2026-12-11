# Mesure sur le cluster : 100 100 contrôles par minute

Date : 2026-12-11. Nœud `mbelfares` (16 cœurs, 16 Go, la machine de développement, qui héberge aussi une vingtaine d'autres
pods). Namespace jetable `guetteur-charge`, piloté par `outils/charge-k8s.sh` (manifestes dans `k8s-charge/`). Image
`guetteur:28026e3b`, `paralleles=48`, limites du pod : 10 cœurs et 6 Gi.

Configuration : `scripts/generer-config.py --applications 910`, soit 9 100 hôtes et 91 000 services, intervalle d'une minute :
100 100 contrôles planifiés par minute. PostgreSQL 17 et Redis 7 dans le même namespace.

## Résultats (régime établi, 6 fenêtres de 30 s, environ 3 minutes)

| Mesure | Valeur |
|---|---|
| Débit moyen | 100 188 contrôles par minute (de 95 268 à 105 623 selon la fenêtre) |
| Créneaux sautés | 0 |
| Contrôles sans réponse | 0 |
| Retard p99 | 1 à 5 ms (une fenêtre à 53 ms) |
| Durée moyenne d'un contrôle | 2 à 4 ms |
| CPU du conteneur `guetteur`, plugins compris | 4,4 à 4,8 cœurs |
| CPU des cibles factices | 0,25 cœur |
| Charge du nœud | 7,5 à 8 sur 16 |
| Avertissements ou erreurs dans le journal | 0 |

Le démarrage à froid (aucun état connu, 100 100 premiers résultats) n'a pas fait chuter le débit : première fenêtre à
environ 100 000 par minute. Voir les réserves ci-dessous.

## Ce qui est mesuré, et ce qui ne l'est pas

- **Le moteur, pas les cibles.** Toutes les cibles sont dans la boucle locale du pod : un conteneur `cibles` accepte la
  connexion TCP et la ferme. Aucune latence réseau, aucun délai dépassé.
- **Mélange de contrôles remplacé.** Le pod n'a ni `CAP_NET_RAW`, ni démon NRPE ou SNMP. Ping, NRPE et SNMP sont donc
  remplacés par `check_tcp` (7 contrôles `check_tcp` et 3 `check_dummy` par hôte, plus le contrôle d'hôte en `check_tcp`).
  Avec un vrai NRPE, voir `mesure-100000.md` : le démon plafonnait à 56 000 à 70 000 par minute.
- **Base de test.** `fsync=off` et `synchronous_commit=off`, disque d'emptyDir. Sur un PostgreSQL de production (Longhorn
  répliqué), l'écriture d'un événement par changement d'état peut redevenir le goulot au démarrage ou lors d'une rafale
  d'alertes (limite notée dans `mesure-100000.md`). Non mesuré ici.
- **Durée courte.** Environ 3 minutes de régime établi : pas de mesure de fuite mémoire ni de dérive sur plusieurs heures.
- **Nœud partagé.** Les mesures de CPU incluent les plugins lancés par Guetteur (même cgroup) mais pas les autres pods du
  nœud. Charge du nœud relevée, non isolée.

## Rejouer

```bash
outils/charge-k8s.sh demarrer     # namespace guetteur-charge ; charge le nœud mbelfares
outils/charge-k8s.sh bilan        # derniers bilans et compteurs CPU
outils/charge-k8s.sh arreter      # Guetteur à zéro réplica
```

## Seconde mesure : fils virtuels, NRPE interne, plugins asynchrones

Date : 2026-12-11, même namespace, même configuration, image `guetteur:9ad52475` (client NRPE interne, contrôles dans des
fils virtuels, `Executant` asynchrone). Différences avec la première mesure : les 27 300 contrôles NRPE (3 par hôte) ne sont
plus remplacés par `check_tcp` mais passent par le client Java contre un faux agent NRPE v2 **en clair** (`check_nrpe -n`,
`k8s-charge/cibles.py`), sans binaire `check_nrpe` dans l'image ; les contrôles restants (ping, SNMP remplacés par
`check_tcp`) lancent toujours un processus. Réglages : `paralleles=48` (processus), `paralleles-reseau=5000`.

Régime établi, 7 fenêtres de 27,5 s consécutives (environ 3 min 15) :

| Mesure | Valeur |
|---|---|
| Débit moyen | environ 100 400 contrôles par minute (45 795 à 49 319 par fenêtre) |
| Créneaux sautés | 0 |
| Contrôles sans réponse | 0 |
| Retard p99 | 1 ms (10 ms et 177 ms pendant les deux premières fenêtres, démarrage) |
| Durée moyenne d'un contrôle | 1 ms |
| Contrôles en vol | 0 à 10 |
| CPU du conteneur `guetteur`, plugins compris | 3,42 cœurs (différence sur 28 s) |
| CPU des cibles factices | 0,30 cœur |
| Throttling du cgroup | 4 périodes en tout |
| Charge du nœud (1 min) | 8,7 à 9,7 sur 16 |
| États | les 27 300 services NRPE à OK ; 0 zombie ; au plus 4 fichiers de sortie temporaires à la fois |

Face à la première mesure (4,4 à 4,8 cœurs), le conteneur consomme environ 1 cœur de moins pour le même débit. La
comparaison n'est pas isolée : les contrôles NRPE ne sont plus des `check_tcp` lancés en processus mais des sockets, et le
faux agent répond (0,05 cœur de plus côté cibles), mais l'image, la durée et l'état du nœud diffèrent aussi.

À ne pas conclure de cette mesure : le faux agent parle en clair, sans TLS anonyme (la poignée de main ADH coûte environ
0,4 ms de CPU par appel en régime établi, mesuré à part : à 455 appels par seconde, de l'ordre de 0,2 cœur de plus) ; les
agents NRPE réels, plus lents et parfois plafonnés (voir `mesure-100000.md`), ne sont pas là ; la durée reste de 3 minutes.
