# Inventaire de l'infrastructure « homelab »

Ce document décrit l'infrastructure réelle sur laquelle les jobs de l'ordonnanceur
APP0000 s'exécutent. Il a été établi par découverte (et non recopié d'une doc) :
`qm list` sur chaque hyperviseur Proxmox, `~/.ssh/config`, les `ScrapeConfig`
Prometheus du cluster, puis des sondes exécutées **depuis le pod APP0000**
(lui-même exécuté par le moteur). La version exploitable de cet inventaire est
`scripts/seed-100k/inventaire-infra.json` : c'est le « seed » des cas de test.

Dernière mise à jour : 2026-11-10.

---

## 1. Hyperviseurs Proxmox VE

Trois hyperviseurs, joignables en SSH (`root`, clé `~/.ssh/id_homelab`) :

| Hôte | IP | API PVE | SSH | node-exporter | VMs |
|---|---|---|---|---|---|
| `minipc1` | 192.168.1.200 | 8006 | 22 | 9100 | pihole (100), opensense (102), postgres (104), k8s-node (201) |
| `laptop` | 192.168.10.201 | 8006 | 22 | 9100 | k8s-worker (201) |
| `dell` | 192.168.10.202 | 8006 | 22 | 9100 | k8s-worker2 (201) |

L'API Proxmox n'est pas lue avec un jeton (aucun jeton n'a été créé) : les
contrôles se font sur la joignabilité TCP de 8006 et sur la réponse HTTP de
l'API (`/api2/json/version` → redirection 301 vers HTTPS).

## 2. Machines virtuelles et services

| Nom | IP | Rôle | Ports contrôlés |
|---|---|---|---|
| `pihole` | 192.168.1.5 | DNS / Pi-hole | 53, 80 |
| `opnsense` | 192.168.20.1 | pare-feu / routeur | 80, 443 |
| `postgres-vm` | 192.168.1.13 | PostgreSQL (airflow, app0003) | 5432, 22 |
| `k8s-node` | 192.168.20.10 | nœud maître Kubernetes | 6443, 10250 |
| `k8s-worker` | 192.168.20.50 | nœud worker Kubernetes | 9100 |
| `k8s-worker2` | 192.168.20.70 | nœud worker Kubernetes | 9100 |
| `ingress` | 192.168.20.100 | ingress-nginx (LoadBalancer MetalLB) | 80, 443 |

## 3. Cluster Kubernetes

- API server : `https://192.168.20.10:6443` (le kubeconfig local pointe vers
  `192.168.1.10:6443`, adresse qui **ne répond plus** ; l'accès se fait par SSH
  sur le nœud maître, ou via `kubectl --server` avec la CA du cluster).
- Namespaces : `app0000`, `app0000-ui`, `app0001..3`, `airflow`, `argocd`,
  `backups`, `gitea`, `ingress-nginx`, `kafka`, `keycloak`, `longhorn-system`,
  `media`, `metallb-system`, `minecraft`, `minio`, `monitoring`, `nextcloud`,
  `nexus`, `outline`, `redis`, `vault`.
- Ordonnanceur : namespace `app0000`, deployment `app` (image
  `registry.homelab.local/spring-boot/app0000:<sha>`), service `app:80`,
  PostgreSQL statefulset `postgres-0` (base `scheduler`, PVC 5 Gio, Longhorn).
- Le pod de l'ordonnanceur tourne sur `eclipse-temurin:21-jre-alpine` : il
  dispose de `sh`, `wget`, `nc`, `nslookup`, `df`, `free` — **pas** de `curl`,
  `ssh`, `psql` ni `pg_dump`.

## 4. Points d'entrée HTTP vérifiés (depuis le pod)

Sont listées uniquement les URL qui répondent **2xx** en HTTP simple depuis le
pod de l'ordonnanceur (le TLS du cluster, signé par la CA mkcert, n'est pas
dans le magasin de confiance de la JVM : les appels `https://` échouent).

| Service | URL |
|---|---|
| Ordonnanceur | `http://app.app0000.svc.cluster.local/actuator/health` |
| Applications 1 à 3 | `http://app000N.app000N.svc.cluster.local/actuator/health` |
| UI | `http://ui.app0000-ui.svc.cluster.local/` |
| Gitea | `http://gitea.homelab.local/api/healthz` |
| Argo CD | `http://argocd.homelab.local/` |
| Grafana | `http://monitoring-grafana.monitoring.svc.cluster.local/api/health` |
| Prometheus | `http://monitoring-kube-prometheus-prometheus.monitoring.svc.cluster.local:9090/-/healthy` |
| Prometheus (API) | `…:9090/api/v1/query`, `/api/v1/targets`, `/api/v1/alerts`, `/api/v1/rules` |
| Alertmanager | `http://monitoring-kube-prometheus-alertmanager.monitoring.svc.cluster.local:9093/-/healthy`, `/api/v2/status` |
| Loki | `http://loki.monitoring.svc.cluster.local:3100/ready`, `/loki/api/v1/labels` |
| kube-state-metrics | `http://monitoring-kube-state-metrics.monitoring.svc.cluster.local:8080/metrics` |
| node-exporter (cluster) | `http://monitoring-prometheus-node-exporter.monitoring.svc.cluster.local:9100/metrics` |
| Exporters PostgreSQL | `http://postgres-exporter-*-prometheus-postgres-exporter.monitoring.svc.cluster.local/metrics` |
| Vault | `http://vault.vault.svc.cluster.local:8200/v1/sys/health` |
| MinIO | `http://minio.homelab.local/minio/health/live` |
| Nexus | `http://nexus.nexus.svc.cluster.local:8081/` |
| Longhorn | `http://longhorn-frontend.longhorn-system.svc.cluster.local/healthz` |
| Airflow | `http://airflow-api-server.airflow.svc.cluster.local:8080/` |
| Média | `jellyfin /health`, `sonarr|radarr|lidarr|prowlarr /ping`, `qbittorrent /` |
| Exposition (ingress) | `http://192.168.1.200:9100/metrics`, `…:192.168.10.201`, `…:192.168.10.202`, `…:192.168.1.13`, `…:192.168.20.10`, `…:192.168.20.50`, `…:192.168.20.70` |

À ne pas utiliser depuis un job `HTTP` (le code n'est pas 2xx) : `nextcloud`
(400), `outline` (301), `keycloak` (404/302), `airflow` via l'ingress (404),
`prometheus` via l'ingress (403 derrière l'oauth2-proxy), `registry` (308),
Proxmox (301).

## 5. Bases de données

| Base | Hôte | Rôle | Accès |
|---|---|---|---|
| `airflow` | 192.168.1.13:5432 | `airflow` | secret `airflow/airflow-metadata-secret` (clé `connection`) → variable secrète `MDP_AIRFLOW` |
| `app0003_db` | 192.168.1.13:5432 | `app0003_user` | secret de l'application `app0003` |
| `scheduler` | `postgres.app0000.svc.cluster.local:5432` | `scheduler` | secret `app0000/scheduler-db` → variable secrète `MDP_SCHEDULER` |
| `gitea` | `gitea-postgresql.gitea.svc:5432` | gitea | secret du namespace `gitea` |
| `keycloak` | `keycloak-postgresql.keycloak.svc:5432` | keycloak | secret du namespace `keycloak` |
| `outline` | `outline-postgresql.outline.svc:5432` | outline | secret du namespace `outline` |

Les sauvegardes de la campagne sont de **vrais** `pg_dump` (compressés, la
taille est mesurée), lancés par des jobs `K8S_JOB` en image `postgres:16-alpine` :
lecture seule, aucune écriture sur les bases.

## 6. Ce que la campagne de charge exerce

- **Opérateur `SHELL`** : dans le pod de l'ordonnanceur — sondes TCP
  (`nc`), lectures de métriques node-exporter (`wget` + `grep`), résolution
  DNS, diagnostics du pod (`df`, `free`, `/proc/loadavg`), réponses HTTP de
  l'API Proxmox.
- **Opérateur `HTTP`** : client Java vers les services du cluster — pages de
  santé, requêtes PromQL, requêtes LogQL, métriques Prometheus.
- **Opérateur `K8S_JOB`** : de vrais `Job` batch/v1 dans le namespace
  `app0000` — sondes réseau depuis un pod, lectures de métriques depuis un
  pod, `pg_dump` et `psql` en lecture seule.

## 7. Limites connues

- L'exécuteur `HTTP` n'envoie pas d'en-tête (`headers` du payload est ignoré) :
  les API nécessitant une authentification par en-tête ne sont pas testables.
- L'exécuteur `HTTP` crée un `HttpClient` par appel : le coût mémoire monte
  avec le parallélisme (mesuré : ~240 Ko par job en cours).
- `URI.create(url)` refuse `{`, `}` et `=` : les requêtes PromQL/LogQL doivent
  être percent-encodées dans le payload.
- L'exécuteur `K8S_JOB` ne supprime jamais les Jobs qu'il crée : ils
  s'accumulent dans le namespace (2 064 Jobs et 2 061 pods après une campagne
  de 10 000 jobs). Nettoyage manuel nécessaire.
- Les variables d'un run sont résolues depuis l'**application de la chaîne**,
  pas depuis celle du job : une chaîne qui mélange des jobs de plusieurs
  applications doit porter les variables sur sa propre application.
- Le tick du moteur est à 30 s, et son coût croît de façon quadratique avec le
  nombre de liens d'une chaîne (le moteur recharge tous les liens de la chaîne
  pour chaque run) : au-delà de quelques centaines d'étapes, mieux vaut
  enchaîner des productions courtes.
- `kubernetes.default.svc` n'est pas joignable en HTTP simple sur le port 80
  (l'API n'écoute que en TLS sur 443).
- Le pod de l'ordonnanceur (`eclipse-temurin:21-jre-alpine`, `/bin/sh`,
  `wget`, `nc`, `nslookup`) ne dispose ni de `curl`, ni de `ssh`, ni de
  `psql`/`pg_dump` : les opérations sur les bases passent par des Jobs
  Kubernetes en image `postgres:16-alpine`.

## 8. Ressources du pod de l'ordonnanceur

| | Avant | Après campagne |
|---|---|---|
| requêtes CPU | 100m | 250m |
| limite CPU | 500m | 1 |
| requêtes mémoire | 256Mi | 512Mi |
| limite mémoire | 512Mi | 1Gi |

À `500m`/`512Mi`, la campagne faisait répondre 503 par l'ingress (le tick
dépassait le délai de la sonde de vivacité) et la JVM tournait à 87 % de sa
limite de mémoire.
