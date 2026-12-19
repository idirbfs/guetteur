#!/bin/sh
# Vérifie le chart : copies à jour, lint strict, rendu, et rendu identique aux manifestes kustomize (même objets, mêmes champs
# hors étiquettes, ordre des listes et noms de ConfigMap à condensé). Exige helm, kubectl (kustomize) et python3 avec PyYAML.
set -e
cd "$(dirname "$0")/.."
scripts/synchroniser-chart.sh --verifier
helm lint charts/guetteur --strict
rendu=$(mktemp); kust=$(mktemp)
trap 'rm -f "$rendu" "$kust"' EXIT
# kustomize (k8s/) déploie un PostgreSQL et un Redis seuls : comparer avec les mêmes réglages (les valeurs par défaut du chart répliquent)
helm template guetteur charts/guetteur -n guetteur --set postgres.replicas=1 --set redis.replicas=1 \
    --set configuration.source=configmap --set guetteur.noeuds=null --set guetteur.nodeSelector.kubernetes\\.io/hostname=mbelfares --set guetteur.replicas=2 --set frontal.replicas=1 --set 'guetteur.proprietes.partage\.mode=null' --set noms.postgres=postgres --set noms.redis=redis --set postgres.storageClassName= --set redis.storageClassName= > "$rendu"
kubectl kustomize k8s > "$kust"
python3 - "$rendu" "$kust" <<'PY'
import json, re, sys, yaml
def charger(f):
    objets = {}
    for d in yaml.safe_load_all(open(f)):
        if not d or d["kind"] == "Namespace":
            continue
        nom = re.sub(r"-[0-9a-z]{10}$", "", d["metadata"]["name"]) if d["kind"] == "ConfigMap" else d["metadata"]["name"]
        objets[(d["kind"], nom)] = d
    return objets
def norm(x):
    if isinstance(x, dict):
        return {k: norm(v) for k, v in x.items() if k not in ("labels", "annotations", "namespace")}
    if isinstance(x, list):
        return sorted((norm(i) for i in x), key=lambda i: json.dumps(i, sort_keys=True))
    if isinstance(x, str):
        return re.sub(r"(guetteur-configuration|thruk-frontal)-[0-9a-z]{10}", r"\1", x)
    return x
chart, kust = charger(sys.argv[1]), charger(sys.argv[2])
ecarts = sorted(set(chart) ^ set(kust))
# le modèle du frontal est généré (une entrée par réplica) : mêmes backends, sans les commentaires
for cle in sorted(set(chart) & set(kust)):
    if cle == ("ConfigMap", "thruk-frontal"):
        continue
    if norm(chart[cle]) != norm(kust[cle]):
        ecarts.append(cle)
if ecarts:
    sys.exit("différences avec kustomize : %s" % ecarts)
print("chart identique à kustomize (%d objets)" % len(chart))
PY
