# Partage de charge entre deux Guetteur

Deux pods (`guetteur-0` et `guetteur-1`, un StatefulSet) se partagent les hôtes. Chacun ordonnance, exécute, garde les états,
notifie et sert son propre Livestatus pour sa moitié. Un Thruk frontal les agrège. Conception :
`docs/superpowers/specs/2026-12-11-partage-de-charge-design.md`.

## Règle de découpage

Un hôte, avec tous ses services, appartient à un réplica :
- à celui de sa variable personnalisée `_REPLICA` (entier de 0 à `total - 1`), qui s'hérite par `use` : un modèle d'hôte
  suffit à étiqueter tout un groupe ;
- sinon à `hash(nom d'hôte en minuscules) % total` (`String.hashCode`, stable).

```
define host {
    use       modele-hote
    host_name pihole
    _REPLICA  1          ; ne répond que depuis le réseau où tourne guetteur-1
}
```

Refusés au démarrage et par `--verifier REPERTOIRE TOTAL` : `_REPLICA` hors bornes ou non entier, `_REPLICA` sur un service,
un parent ou une dépendance entre deux hôtes de réplicas différents (poser la même étiquette sur les deux).

## Réglages

| Réglage | Défaut | Rôle |
|---|---|---|
| `guetteur.partage.total` | 1 | nombre de réplicas ; 1 : pas de partage, comportement inchangé |
| `guetteur.partage.indice` | `auto` | 0 à `total - 1`, ou `auto` : l'ordinal à la fin du nom d'hôte du pod (`guetteur-1` donne 1) |

## Ce qui est séparé par réplica

- **Redis** : la clé est suffixée de l'indice (`guetteur:etats:0`, `guetteur:etats:1`) dès que `total` dépasse 1. Sinon la
  relecture au démarrage supprimerait les états de l'autre moitié.
- **PostgreSQL** (une base commune) : colonne `replica` sur `evenement` et `notification` (migration V4, les lignes
  existantes sont au réplica 0) ; chaque réplica n'écrit, ne lit et n'envoie que les siennes. Les identifiants des
  commentaires et des downtimes ont un reste de division par `total` égal à l'indice (aucune collision). Les commentaires,
  downtimes et acquittements d'un hôte de l'autre réplica ne sont ni montrés ni traités ni effacés.
- **Livestatus** : par pod, lié à `127.0.0.1` (Flannel n'applique pas les NetworkPolicy : l'ouvrir au réseau du cluster
  l'ouvrirait à n'importe quel pod).

## Thruk

Chaque pod a son Thruk voisin (comme avant). Le Thruk frontal (`k8s/thruk-frontal.yaml`, Service `thruk`, Ingress
`guetteur.homelab.local`) a un backend `http` par Guetteur (`k8s/configuration-thruk/frontal.conf`) et s'authentifie avec la
clé `thruk-cle` du Secret `guetteur-secrets` (fichier `/var/lib/thruk/secret.key` du Thruk voisin). Mesuré en essai : hôtes et
services des deux moitiés sans doublon, une commande posée depuis le frontal n'arrive qu'au Guetteur concerné.

Secret existant sans `thruk-cle` (installation d'avant le partage), hors de Git :

```bash
kubectl -n guetteur patch secret guetteur-secrets --type merge \
  -p "{\"stringData\":{\"thruk-cle\":\"$(openssl rand -hex 24)\"}}"
```

## Limites

- **Pas de haute disponibilité** : si un pod tombe, sa moitié n'est plus supervisée jusqu'à son retour. `guetteur.secours`
  (verrou Redis) n'est pas branché par moitié.
- **Placement** : les deux pods vont sur `mbelfares` (seul nœud où le registre est de confiance). `_REPLICA` partage la
  charge mais ne donne pas encore un réseau différent : pour cela, un second nœud (confiance du registre installée) et une
  anti-affinité.
- **Passage de 1 à 2** : les états Redis repartent de zéro (nouvelles clés). Les hôtes sont revérifiés en un intervalle.
- **Pas de rééquilibrage à chaud** : changer `total` change le découpage.
- Les graphes (liens `guetteur.mesures.graphe`) n'ont pas été essayés à travers le frontal.
