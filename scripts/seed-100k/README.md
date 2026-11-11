# Outillage de charge APP0000

Outillage de la campagne de charge : **100 000 jobs** définis dans l'ordonnanceur
(tous opérateurs : `SHELL`, `HTTP`, `K8S_JOB`), un **graphe de 150 étapes
chaînées**, et un lanceur de vagues qui exécute le catalogue contre
l'infrastructure réelle.

Tout passe par l'**API REST** (`/api/v1`) : mêmes contrôles, même audit, mêmes
verrous que l'UI. Aucun accès direct à la base pour l'écriture.

## Fichiers

| Fichier | Rôle |
|---|---|
| `inventaire-infra.json` | Le « seed » : l'inventaire réel découvert (hyperviseurs Proxmox, VM, services du cluster, bases, requêtes PromQL/LogQL). |
| `api.py` | Client HTTP : TLS vérifié avec la CA mkcert du cluster, `Host: app0000.homelab.local`, en-tête `X-Operator`. |
| `catalogue.py` | Génération du catalogue : 125 cas de test réels × répétitions = 100 000 jobs. |
| `preparation.py` | Création des applications et des variables **secrètes** (mots de passe des bases). |
| `seed_catalogue.py` | Pousse le catalogue via `POST /jobs` (reprise possible). |
| `seed_chaine_150.py` | Crée et publie le graphe de 150 étapes (`PUT /chains/{id}/design`), puis le déclenche. |
| `lancer_vagues.py` | Exécute le catalogue par vagues (chaînes éphémères, niveaux parallèles, garde-fou K8S). |
| `rapport.py` | Bilan de campagne (jobs, runs, statuts, durées, échecs). |
| `nettoyer.py` | Supprime les artefacts de campagne (jobs hors catalogue, chaînes de vague, variables). |

## Pré-requis

- Python 3.10+ (aucune dépendance externe : uniquement la bibliothèque standard).
- La CA mkcert du cluster, extraite ainsi :

  ```bash
  kubectl get cm mkcert-ca -n gitea-runner -o jsonpath='{.data.ca\.crt}' > /tmp/opencode/ca.crt
  ```

- Les mots de passe des bases **dans l'environnement** (jamais dans le dépôt) :

  ```bash
  export MDP_AIRFLOW=...        # rôle airflow sur la VM PostgreSQL 192.168.1.13
  export MDP_SCHEDULER=...      # rôle scheduler sur le PostgreSQL du cluster
  ```

  Les valeurs sont stockées dans l'ordonnanceur comme variables **secrètes**
  (portée application) : masquées dans l'API, l'UI et l'audit.

- Variables d'environnement possibles : `APP0000_HOTE`, `APP0000_IP`,
  `APP0000_PORT`, `APP0000_BASE`, `APP0000_CA`, `APP0000_OPERATEUR`.

## Utilisation

```bash
cd scripts/seed-100k

# 1. Catalogue : 100 000 jobs (reprise possible, ~20 min à 32 workers)
python3 seed_catalogue.py --total 100000 --travailleurs 32

# 2. Graphe de 150 étapes : publication atomique puis déclenchement
python3 seed_chaine_150.py --reprendre --lancer

# 3. Exécution par vagues (500 à 1000 jobs par vague, max 200 jobs K8S par vague)
python3 lancer_vagues.py --vagues 10 --taille 1000 --niveau 200 --max-k8s 200

# 4. Bilan
python3 rapport.py
```

## Garde-fous

- **Nombre de vrais Jobs Kubernetes** : plafonné par vague (`--max-k8s`, 200 par
  défaut) pour ne pas saturer l'API server ni `etcd`. *Attention : l'exécuteur
  `K8S_JOB` ne supprime jamais les Jobs qu'il crée — un nettoyage
  (`kubectl -n app0000 delete jobs -l app.kubernetes.io/managed-by=app0000-ordonnanceur`)
  est nécessaire après la campagne.*
- **Taille de vague** : `--taille` (jobs par vague) et `--niveau` (jobs
  exécutés en parallèle dans un niveau).
- **Pas de liens entre les jobs d'une vague** (`--liens aucun`, par défaut) :
  le moteur recharge la liste complète des liens de la chaîne pour chaque run,
  si bien qu'une chaîne de 1 000 étapes et 830 liens fait passer le tick de
  30 s à plus de 5 minutes. Avec `--liens niveaux`, les niveaux sont enchaînés
  par des portes `ALWAYS`.
- **Variables** : elles sont résolues depuis l'**application de la chaîne** ;
  `preparation.py` crée donc `MDP_AIRFLOW` et `MDP_SCHEDULER` dans toutes les
  applications de charge.
- **Aucune écriture destructive** : les jobs de sauvegarde font des
  `pg_dump` en lecture seule ; les contrôles sont des lectures (métriques,
  pages de santé, ports TCP, PromQL, LogQL).

## Reprise

Les scripts sont reprisables :

- `seed_catalogue.py` ignore les jobs déjà présents (reprise après une
  interruption) ;
- `lancer_vagues.py` accepte `--exclus` (jobs déjà utilisés), `--suivi`
  (identifiants exécutés, ajoutés à chaque vague) et `--jobs-fichier`
  (rejouer un lot précis, typiquement les jobs en échec).

## Sorties

Les fichiers produits sont dans `scripts/seed-100k/.sortie/` (ignoré par git) :

- `manifeste-catalogue.jsonl` : un job par ligne (`id`, `nom`, `type`,
  `famille`, `attendu`) ;
- `bilan-vagues.json` : statut des runs par vague et échecs ;
- `bilan-campagne.json` : bilan global.
