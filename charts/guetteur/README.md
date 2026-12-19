# Chart Helm de Guetteur

Déploie Guetteur comme les manifestes de `k8s/` (même objets, mêmes champs : `scripts/verifier-chart.sh` le contrôle) : le
StatefulSet `guetteur` (deux réplicas, un Thruk voisin chacun), PostgreSQL, Redis, le Thruk frontal et son Ingress, la NetworkPolicy,
le `PodMonitor` et les trois dashboards Grafana. Argo CD continue de lire `k8s/` avec kustomize : le chart est une autre voie
d'installation, pas son remplaçant.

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
| `guetteur.replicas` | nombre de Guetteur ; change `GUETTEUR_PARTAGE_TOTAL`, le découpage des hôtes et les backends du Thruk frontal |
| `guetteur.proprietes.<clé>` | tout réglage `guetteur.<clé>` de `application.properties` (`--guetteur.<clé>=…`) ; `null` retire un défaut. Exemple : `--set guetteur.proprietes.kafka\\.serveurs=null` |
| `guetteur.nodeSelector`, `frontal.nodeSelector` | placement (vider pour un cluster sans nœud dédié) |
| `export.enabled`, `export.volume` | export CSV ; le volume est libre (hostPath, PVC, nfs…) |
| `postgres.enabled: false` + `baseExterne.url` | base existante |
| `redis.enabled: false` | Redis existant : l'URL est dans la clé `redis-url` du Secret |
| `ingress.*`, `frontal.enabled` | interface |
| `networkPolicy.enabled`, `podMonitor.enabled`, `dashboards.enabled` | à couper sans NetworkPolicy, sans opérateur Prometheus ou sans Grafana |
| `secrets.nom`, `secrets.creer` | Secret existant (défaut) ou créé par le chart (`secrets.valeurs`, pour des essais : les valeurs passent par Helm) |

## Ce que le chart garde de la conception

- Le nom du ConfigMap des `.cfg` porte un condensé de son contenu : modifier une supervision redéploie les pods un à un.
- La mise à jour attend qu'un pod ait traité ses premiers résultats (`readinessProbe` sur `/ready`, `minReadySeconds`) avant de remplacer le
  suivant : `docs/exploitation/exploitation.md`, section 4.
- Les mots de passe ne sont jamais dans les valeurs par défaut : le Secret est créé hors de Git.

## Les fichiers de supervision et les dashboards

Les `.cfg` et les dashboards vivent dans `k8s/` (source de vérité de kustomize). Un chart ne lit que ses propres fichiers : après
une modification, `scripts/synchroniser-chart.sh` les copie dans `charts/guetteur/files/`. `scripts/verifier-chart.sh` échoue si les
copies ne sont pas à jour, puis lance `helm lint --strict` et compare le rendu à `kubectl kustomize k8s`.
Le modèle du Thruk frontal est généré par le chart (un backend par réplica).

## Limites

- L'étiquette d'image n'est pas réécrite par `deploy.yaml` (il réécrit `k8s/`) : la passer avec `--set images.guetteur.etiquette=…`
  ou la committer dans `values.yaml`.
- Des PVC de PostgreSQL et de Redis qui existent déjà sont repris tels quels si les noms (`noms.*`) n'ont pas changé.
- Pas de `helm test` ni de dépôt de charts publié.
