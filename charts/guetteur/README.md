# Chart Helm de Guetteur

Déploie Guetteur : le
StatefulSet `guetteur` (deux réplicas, un Thruk voisin chacun), PostgreSQL, Redis, le Thruk frontal et son Ingress, la NetworkPolicy,
le `PodMonitor` et les trois dashboards Grafana. Argo CD lit cette chart directement (application `guetteur`, dépôt `homelab/argocd`) ; il n'y a plus de kustomize ni de `k8s/` (retirés le 2026-12-20).

## Toutes les values

[`values-reference.yaml`](values-reference.yaml) liste **toutes** les values de la chart, chacune précédée de sa documentation (rôle, valeurs permises, effet), avec sa valeur par
défaut ; des blocs « exemple » en commentaire montrent d'autres formes (volume NFS, TLS de l'Ingress, variables d'environnement…). `values.yaml` porte les mêmes valeurs : c'est lui
que Helm et Argo CD chargent. `scripts/verifier-chart.sh` garde les deux exacts : mêmes valeurs, toutes les clés lues par les templates présentes, un commentaire juste avant chaque
clé, et un rendu identique avec l'un ou l'autre. Pour changer un réglage, copier la clé voulue dans un fichier à soi (`-f mes-valeurs.yaml`) ; en cas de modification des
valeurs par défaut, mettre à jour les deux fichiers.

## Installer

```bash
# 1. le Secret, hors de Git (une fois)
KUBECONFIG=~/.kube/config-homelab scripts/secrets-k8s.sh
# 2. le chart
helm upgrade --install guetteur charts/guetteur -n guetteur --create-namespace
# autre cluster : surcharger ce qui change
helm upgrade --install guetteur charts/guetteur -n guetteur -f mes-valeurs.yaml
```

Les valeurs par défaut sont celles du homelab (nœud `mbelfares`, hostPath `/mnt/guetteur-export`, Kafka du cluster, Ingress
`guetteur.homelab.local`). Chaque bloc de `values.yaml` est commenté.

## Valeurs utiles

| Valeur | Effet |
|---|---|
| `images.guetteur.etiquette`, `images.thruk.etiquette` | version déployée (8 premiers caractères du commit, voir `deploy.yaml`) |
| `guetteur.replicas`, `frontal.replicas` | nombre de Guetteur (3 par défaut) et de Thruk frontaux (3) ; change `GUETTEUR_PARTAGE_TOTAL`, le découpage des hôtes et les backends du Thruk frontal |
| `guetteur.proprietes.partage\.mode` | `dynamique` (défaut du chart) : un chef répartit les hôtes ; `null` retire le réglage : statique, hash du nom ou `_REPLICA` |
| `guetteur.proprietes.<clé>` | tout réglage `guetteur.<clé>` de `application.properties` (`--guetteur.<clé>=…`) ; `null` retire un défaut. Exemple : `--set guetteur.proprietes.kafka\\.serveurs=null` |
| `guetteur.nodeSelector`, `frontal.nodeSelector` | placement (vider pour un cluster sans nœud dédié) |
| `export.enabled`, `export.volume` | export CSV ; le volume est libre (hostPath, PVC, nfs…) |
| `postgres.enabled: false` + `baseExterne.url` | base existante |
| `redis.enabled: false` | Redis existant : l'URL est dans la clé `redis-url` du Secret |
| `ingress.*`, `frontal.enabled` | interface |
| `networkPolicy.enabled`, `podMonitor.enabled`, `dashboards.enabled` | à couper sans NetworkPolicy, sans opérateur Prometheus ou sans Grafana |
| `secrets.nom`, `secrets.creer` | Secret existant (défaut) ou créé par le chart (`secrets.valeurs`, pour des essais : les valeurs passent par Helm) |

## Réplication de PostgreSQL et de Redis

Les valeurs par défaut répliquent déjà (3 pods chacun, noms `postgresql` et `redis-ha`) ; la procédure de bascule de la prod est dans `docs/exploitation/migration-ha.md`. Un pod chacun, comme `k8s/` :

```bash
helm upgrade --install guetteur charts/guetteur -n guetteur --set redis.replicas=1 --set postgres.replicas=1 --set noms.postgres=postgres --set noms.redis=redis
```

| | Redis (`redis.replicas` > 1) | PostgreSQL (`postgres.replicas` > 1) |
|---|---|---|
| Moteur | Redis 7 + une **sentinelle** par pod | **Patroni** (image Spilo `ghcr.io/zalando/spilo-17`) |
| Rôles | un maître, les autres suivent | un primaire, les autres en réplication continue |
| Élection | majorité des sentinelles (`redis.sentinel.quorum`, 2 pour 3) | verrou dans l'API Kubernetes (objets `endpoints` du cluster `postgres-ha`) |
| Adresse de Guetteur | `redis-sentinel://…/0?sentinelMasterId=guetteur` : il suit le maître | Service `postgres`, qui ne vise que le pod `role=master` : adresse inchangée |
| Bascule mesurée (essai du 2026-12-19) | **7 s**, données gardées, ancien maître revenu en réplica | **4 s**, données gardées, ancien primaire revenu en réplica |
| Réplication | asynchrone : les dernières secondes d'états peuvent manquer (elles se refont) | asynchrone, ou `postgres.patroni.synchrone: true` (rien ne se perd, une écriture attend un réplica) |

- **Trois pods** : le quorum de 2 sentinelles et l'élection de Patroni exigent une majorité ; avec deux pods la perte d'un seul bloque la bascule.
- **Placement** : un pod par nœud autant que possible (`antiAffinite`, préférence). PostgreSQL et Redis n'ont pas de `nodeSelector` : leurs images
  viennent de Docker Hub et de `ghcr.io`, que les nœuds savent tirer (l'image Spilo pèse 600 Mo). Guetteur reste, lui, sur son nœud de confiance du registre.
- **Un seul mot de passe** (`base-motdepasse`) sert au superutilisateur, à la réplication et à l'application ; `redis-motdepasse` à Redis et aux sentinelles
  (les sentinelles elles-mêmes n'ont pas de mot de passe : réseau du cluster seulement).
- **Passer de 1 à 3 sur une base existante** n'est pas une montée de version : les données ne se déplacent pas. Sauvegarder (`pg_dump`), installer le
  PostgreSQL répliqué (nouveaux volumes), restaurer. Pour Redis, rien à faire : les états se refont en un intervalle de contrôle.
- **Ce que cela ne supprime pas** : pendant la bascule de PostgreSQL (quelques secondes) les résultats dont la suite ne peut pas s'écrire perdent leur événement
  et leur notification (`Suite du résultat en échec`, limite A2 de `docs/exploitation/limites-et-manques.md`). La réplication raccourcit la panne, elle ne la rend pas
  invisible.
- Un `PodDisruptionBudget` (`maxUnavailable: 1`) protège chaque ensemble des évictions volontaires.

## Ce que le chart garde de la conception

- Le nom du ConfigMap des `.cfg` porte un condensé de son contenu : modifier une supervision redéploie les pods un à un.
- La mise à jour attend qu'un pod ait traité ses premiers résultats (`readinessProbe` sur `/ready`, `minReadySeconds`) avant de remplacer le
  suivant : `docs/exploitation/exploitation.md`, section 4.
- Les mots de passe ne sont jamais dans les valeurs par défaut : le Secret est créé hors de Git.

## Les fichiers de supervision et les dashboards

Les `.cfg` et les dashboards vivent dans `charts/guetteur/files/` (`configuration/` et `dashboards/`) : c'est la source de vérité, sans copie. `scripts/verifier-chart.sh` lance
`helm lint --strict` et rend trois profils (valeurs par défaut, source `configmap`, un seul PostgreSQL et un seul Redis).
Le modèle du Thruk frontal est généré par le chart (un backend par réplica).

## Limites

- `deploy.yaml` réécrit aussi les étiquettes `images.guetteur` et `images.thruk` de `values.yaml` à chaque déploiement sur `main` ; pour un autre
  cluster, les passer avec `--set images.guetteur.etiquette=…`. Une étiquette antérieure à la sonde `/ready` ne devient jamais prête.
- Des PVC de PostgreSQL et de Redis qui existent déjà sont repris tels quels si les noms (`noms.*`) n'ont pas changé.
- Pas de `helm test` ni de dépôt de charts publié.
