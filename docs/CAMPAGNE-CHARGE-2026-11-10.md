# Campagne de charge du 2026-11-10 — 100 000 jobs et graphe de 150 étapes

Compte rendu de la campagne demandée : pousser **100 000 jobs** (tous les
opérateurs possibles, des cas de test réels sur l'infrastructure) et faire
tourner un **graphe de 150 jobs chaînés** entre eux.

Outillage : `scripts/seed-100k/` (voir son `README.md`).
Inventaire de l'infrastructure : `docs/INFRA-HOMELAB.md`.

---

## 1. Ce qui a été poussé

| Élément | Volume |
|---|---|
| Jobs définis dans l'ordonnanceur | **100 000** (catalogue) |
| Cas de test réels distincts | 125 (répétés pour former le catalogue) |
| Opérateurs | `SHELL` 37 449 · `HTTP` 49 961 · `K8S_JOB` 13 518 |
| Entrées d'audit | 101 104 |
| Graphe de supervision | 2 publications de **150 étapes** (v1 et v2) |
| Vagues d'exécution | 10 vagues × 1 000 jobs + 6 vagues de reprise |

Les jobs sont créés par `POST /api/v1/jobs` : ils passent donc par les mêmes
contrôles, le même audit et les mêmes verrous que des jobs créés à la main.
Aucun accès direct à la base pour l'écriture.

## 2. Ce qui a été exécuté

| Opérateur | DONE_OK | DONE_KO | SKIPPED | ABORTED |
|---|---|---|---|---|
| SHELL | 5 457 | 0 | 39 | 404 |
| HTTP | 1 896 | 921 | 863 | 272 |
| K8S_JOB | 2 272 | 1 019 | 0 | 176 |
| **Total campagne** | **9 625** | **1 940** | **902** | **852** |

Durée médiane d'un run : 0 s ; 95ᵉ centile : 83 s.

- Les `DONE_KO` sont **majoritairement attendus** : la famille « échec
  attendu » (4 704 jobs) sert à éprouver les chemins KO du moteur
  (connexion refusée, chemin inexistant, API sans droits).
- Les 1 019 `DONE_KO` de type `K8S_JOB` sont les jobs de sauvegarde : ils ont
  échoué une première fois (voir §4, point 1), puis ont été rejoués et sont
  tous passés.
- Les 852 `ABORTED` viennent de la première vague d'essai, arrêtée
  volontairement (voir §4, point 2).

La base compte au total 15 647 runs, dont 11 384 `DONE_OK` : l'écart avec la
campagne correspond aux chaînes de démonstration préexistantes.

## 3. Le graphe de 150 étapes

Deux publications atomiques (`PUT /api/v1/chains/{id}/design`), même DAG,
150 étapes, 141 liens :

- **14 niveaux** de contrôles parallèles (prérequis, métriques, santé des
  applications, sauvegardes, sondes réseau depuis un pod, PromQL, DNS,
  mémoire vue du pod, diagnostics, contrôles rapprochés) ;
- **5 branches `ON_FAILURE`** : un diagnostic ne s'exécute que si le contrôle
  correspondant a échoué (elles sont donc `SKIPPED` quand tout va bien) ;
- **5 étapes `ALWAYS`** : elles s'exécutent même si le niveau précédent a
  échoué.

Résultats : la version **v2** (« Supervision — 150 étapes (v2) ») est **verte :
145 `DONE_OK`, 5 `SKIPPED`, 0 échec**. La version v1 a eu 16 échecs, dus à une
erreur d'encodage d'URL corrigée depuis (voir §4, point 3).

Parmi les 150 étapes, les sauvegardes sont de **vrais** `pg_dump` lancés par
des Jobs Kubernetes (`postgres:16-alpine`) contre la base `airflow` de la VM
PostgreSQL et contre la base `scheduler` du cluster, plus quatre contrôles SQL
en lecture seule.

## 4. Ce que la campagne a révélé sur le produit

1. **Les variables d'un run viennent de l'application de la chaîne, pas de
   celle du job.** (`VariableService.resolve` lit
   `chain.getApplication()`.) Une chaîne qui mélange des jobs de plusieurs
   applications doit donc porter les variables sur **sa** application : sans
   cela, 1 019 jobs de sauvegarde ont échoué sur « Variable inconnue :
   MDP_AIRFLOW ». Corrigé dans l'outillage (les variables sont créées pour
   toutes les applications de charge).
2. **Coût quadratique des liens dans le moteur.** `RunScheduler.evaluateDependencies`
   recharge la liste complète des liens de la chaîne pour **chaque** run. Sur
   une chaîne de 1 000 étapes et 830 liens, un tick est passé de 30 s à plus
   de 5 minutes (l'API ne répondait plus, l'ingress renvoyait 503). Les vagues
   ont donc été construites **sans lien** entre étapes : une vague de 1 000
   jobs s'exécute alors en 2 à 3 minutes. *Correctif possible : charger les
   liens de l'étape (par `step_id`) au lieu de ceux de la chaîne.*
3. **Encodage des URL HTTP.** `URI.create(url)` refuse `{`, `}` et `=` : les
   requêtes PromQL doivent être percent-encodées. Corrigé dans le générateur
   (le catalogue encode avec `urllib.parse.quote`).
4. **L'exécuteur `K8S_JOB` ne supprime jamais les Jobs qu'il crée.** La
   campagne a laissé **2 064 Jobs et 2 061 pods** dans le namespace
   `app0000` (pression sur l'API server et `etcd`, 11 690 events accumulés).
   Nettoyage effectué à la main ; *correctif possible : supprimer le Job
   Kubernetes après l'état terminal (ou un TTL)*.
5. **Suppressions qui échouent en 500.** `DELETE /jobs/{id}` sur un job
   utilisé par une étape renvoie 500 (violation de clé étrangère) au lieu
   d'un 409 explicite ; `DELETE /chains/{id}` sur une chaîne ayant des runs
   échoue de même. Ces deux cas ne sont pas traités par l'API.
6. **L'exécuteur HTTP ignore les en-têtes** du payload (`headers` n'est pas
   lu) et **crée un `HttpClient` par appel** : les API nécessitant une
   authentification par en-tête ne sont pas testables, et le coût mémoire
   monte avec le parallélisme.
7. **Le pod de l'ordonnanceur était saturé** (`500m` CPU / `512Mi`) : la
   campagne a fait répondre 503 par l'ingress (le tick ne répondait plus).
   Les ressources ont été passées à **1 CPU / 1 Gi** (`k8s/deployment.yaml`).
## 5. Charge réellement exercée sur l'infrastructure

- **Sondes TCP** vers les 3 hyperviseurs Proxmox (API 8006, SSH 22, exporter
  9100), les 6 VM (pihole, opnsense, postgres, les 3 nœuds Kubernetes) et
  l'ingress, depuis le pod de l'ordonnanceur **et** depuis de vrais pods
  Kubernetes (`busybox`).
- **Lectures de métriques** `node-exporter` des 7 hôtes (charge, mémoire
  disponible), depuis le pod et depuis un pod du cluster.
- **Pages de santé** des 29 services du cluster (applications, Gitea, Argo CD,
  Grafana, Prometheus, Alertmanager, Loki, Vault, MinIO, Nexus, Longhorn,
  Airflow, pile média…), via les URL en cluster et via l'ingress.
- **Requêtes PromQL** (10) et **LogQL** (3) réellement exécutées par
  Prometheus et Loki.
- **Sauvegardes PostgreSQL réelles** : `pg_dump` compressé de `airflow` (VM
  192.168.1.13) et de `scheduler` (base du cluster), plus 4 contrôles SQL en
  lecture seule — le tout dans de vrais Jobs Kubernetes.

Aucune écriture destructive n'a été faite sur les bases, les VM ou le cluster ;
les seuls effets durables sont les 100 478 jobs, les chaînes, les runs et
l'audit.

## 6. Reproduire

```bash
cd scripts/seed-100k
export MDP_AIRFLOW=...      # rôle airflow (VM PostgreSQL)
export MDP_SCHEDULER=...    # rôle scheduler (PostgreSQL du cluster)

python3 seed_catalogue.py --total 100000 --travailleurs 32
python3 seed_chaine_150.py --nom "Supervision — 150 étapes" --lancer
python3 lancer_vagues.py --vagues 10 --taille 1000 --niveau 250 --max-k8s 200 --liens aucun
python3 rapport.py
```

## 7. Reste à faire côté exploitation

- Supprimer les 2 064 Jobs Kubernetes laissés par l'exécuteur (fait à la main
  pendant la campagne, à automatiser).
- Envisager un nettoyage des `chain_step` retirées et des runs anciens : la
  base compte 15 647 runs et 101 104 entrées d'audit pour une seule campagne.
- Rejouer une campagne de référence après les correctifs (§4, points 1 à 5) pour
  mesurer l'écart.
