# Partage de charge entre plusieurs Guetteur

Deux modes : **statique** (ci-dessous, défaut) et **dynamique** (voir « Répartition dynamique » plus bas).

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

Chaque pod a son Thruk voisin (comme avant). Le Thruk frontal (`charts/guetteur/templates/thruk-frontal.yaml`, Service `thruk`, Ingress
`guetteur.homelab.local`) a un backend `http` par Guetteur (`charts/guetteur/templates/configmap-thruk-frontal.yaml`) et s'authentifie avec la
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

## Répartition dynamique

> **En prod depuis le 2026-12-19** (chart Helm, `guetteur.proprietes.partage.mode: dynamique`, 3 réplicas, Redis répliqué avec sentinelles). Le passage de statique à
> dynamique abandonne les états `guetteur:etats:<indice>` : tout est revérifié en un intervalle, et les problèmes déjà ouverts sont notifiés une nouvelle fois (le
> dernier numéro de notification vit dans l'état). Pendant la mise à jour roulante, les anciens pods (statiques) et les nouveaux (dynamiques) contrôlent
> en double quelques minutes. Le dashboard « Guetteur : technique » montre le chef (verrou `repartition`) et les objets de chaque pod.

`guetteur.partage.mode=dynamique` (variable `GUETTEUR_PARTAGE_MODE`). Plus besoin d'étiquettes : le nombre de réplicas
vivants et la charge mesurée décident. Conception : `docs/superpowers/specs/2026-12-15-repartition-dynamique-design.md`.

```
GUETTEUR_PARTAGE_MODE=dynamique
GUETTEUR_PARTAGE_TOTAL=4        # réplicas au plus (StatefulSet jusqu'à 4) ; sert aux identifiants, pas à la répartition
GUETTEUR_REDIS_URL=...          # obligatoire
```

### Comment ça marche

- Chaque réplica signale sa présence dans Redis toutes les `battement` (5 s) ; le signal expire après `presence` (15 s).
- Le **chef** (verrou Redis, un autre le remplace s'il tombe) calcule l'affectation hôte → réplica et la publie.
- Les autres la suivent **à chaud**, sans redémarrer : `Donnees.appliquer` remplace les hôtes d'un bloc (un hôte qui reste
  garde son objet, sa ligne, son état et ses tâches) et prévient ceux qui suivent les hôtes : ordonnanceur, états Redis,
  commentaires et downtimes, notifications, dépendances, escalades, oscillations.
- Le passage d'un hôte d'un réplica à l'autre se fait en deux temps, pour qu'il ne soit jamais contrôlé par deux : celui qui
  le perd arrête ses contrôles, écrit son dernier état dans Redis et **acquitte** l'affectation ; celui qui le gagne attend
  ces acquittements (au plus `transfert`, 60 s), relit l'état, les commentaires et les downtimes, puis commence.
- Un réplica qui démarre attend une affectation qui le compte, puis les acquittements des autres : le tout premier attend
  que la présence se stabilise (`stabilisation`, 30 s) ; un pod qui revient après un redémarrage la retrouve tout de suite.
- Un changement de configuration (RESTART_PROGRAM depuis Thruk) se recharge aussi à chaud : fichiers relus et vérifiés, un
  hôte modifié est retiré puis ajouté, un hôte intact garde son état. Un hôte nouveau va à `hash(nom) % vivants` jusqu'à la
  réévaluation suivante du chef. Une configuration refusée laisse tourner l'ancienne.
- Si l'application à chaud échoue, le pod redémarre (code 75) et repart de zéro : Kubernetes relance tout conteneur qui
  sort, `scripts/lancer.sh` relance le code 75.

### Quand le chef recalcule

| Événement | Délai |
|---|---|
| un réplica apparaît ou disparaît | quand la liste des vivants est restée stable `stabilisation` (30 s) : un pod qui redémarre en moins de `presence` + `stabilisation` ne déclenche rien |
| un hôte est ajouté ou retiré de la configuration | au prochain contrôle périodique (`reevaluation`, 10 min) ; entre-temps un hôte nouveau va à `hash(nom) % vivants`, pareil pour tous |
| la charge est devenue inégale | au prochain contrôle périodique, si le déséquilibre dépasse `seuil` (0,2) et que le nouveau calcul le réduit |

### Ce qui compte comme charge

Un contrôle pèse `durée / intervalle` (nombre moyen de contrôles en vol), **pendant les heures où sa période de contrôle est
ouverte** : un service limité aux heures de bureau pèse sur sa semaine de 8 h à 18 h, pas la nuit. La durée est
`execution_time` des états Redis (plancher 0,05 s, valeur des contrôles jamais mesurés). Le calcul vise la plus basse
**pointe** de charge sur les 168 heures de la semaine pour chaque réplica : deux hôtes lourds à des heures différentes
peuvent partager un réplica. Un hôte reste où il est tant que son réplica ne dépasse pas sa part moyenne plus `tolerance`
(0,1) : peu d'hôtes changent de pod.

### Contraintes

- Les hôtes liés par `parents` ou une dépendance forment un bloc qui reste ensemble (plus de refus à la validation).
- `_REPLICA` reste, comme épinglage : l'hôte (et son bloc) va au réplica de cet indice tant qu'il est vivant. Sinon il est
  supervisé ailleurs, avec un avertissement du chef. Deux étiquettes différentes dans un bloc sont refusées.
- États Redis : un seul hash pour tous (`guetteur:etats`), l'état d'un hôte le suit. Les réglages généraux (notifications
  actives, etc.) restent par réplica (`\u0001statut:<indice>`). Passer de statique à dynamique abandonne les clés
  `guetteur:etats:<indice>` : les états repartent de zéro.
- PostgreSQL : l'historique et les notifications en attente suivent l'**hôte**, pas le réplica qui les a écrits (colonne
  `replica` ignorée, sauf pour les événements sans hôte).
- `--verifier REPERTOIRE TOTAL dynamique` valide une configuration pour ce mode.

### Réglages

| Réglage | Défaut | Rôle |
|---|---|---|
| `guetteur.partage.mode` | `statique` | `statique` ou `dynamique` |
| `guetteur.partage.battement` | 5s | période du signal de présence et de la surveillance de l'affectation |
| `guetteur.partage.presence` | 15s | durée de vie du signal (aussi le mandat du chef) |
| `guetteur.partage.stabilisation` | 30s | présence inchangée avant de recalculer |
| `guetteur.partage.reevaluation` | 10m | période du contrôle de la charge et des hôtes |
| `guetteur.partage.seuil` | 0.2 | déséquilibre à partir duquel on redistribue |
| `guetteur.partage.tolerance` | 0.1 | écart toléré à la part moyenne avant de déplacer un hôte |
| `guetteur.partage.transfert` | 60s | attente maximale des acquittements des réplicas vivants qui rendent des hôtes |
| `guetteur.partage.isolement` | 10s | registre sans réponse depuis cette durée : le réplica cesse de contrôler. Inférieur à `presence`, ou `0s` pour ne jamais s'isoler |

### Limites

- Un hôte qui change de réplica n'est contrôlé par personne le temps du transfert (en général moins d'une seconde). Le
  nouveau propriétaire attend les acquittements des réplicas **vivants** ; un réplica mort ou coupé de Redis n'en donne pas
  et n'est pas attendu (voir « Redis injoignable »). Seul un réplica qui bat mais n'acquitte pas (processus bloqué) fait
  attendre jusqu'à `transfert`, après quoi l'hôte peut être contrôlé par les deux.
- Un contrôle déjà lancé sur un hôte qui part se termine, mais son résultat est jeté.
- Redis injoignable : après `isolement` (10 s, plus court que `presence`) le réplica cesse de contrôler, parce que les
  autres le croient mort et reprennent ses hôtes ; il reprend quand Redis revient. **Revers : une panne de Redis plus longue
  que `isolement` arrête toute la supervision**, car chaque réplica s'arrête. `isolement=0s` garde les contrôles pendant la
  panne, au risque d'un double contrôle si seul un réplica perd Redis.
- Le chef lit tout le hash d'états pour mesurer les durées à chaque calcul : prévu pour des dizaines de milliers de
  services, à revoir au-delà.
