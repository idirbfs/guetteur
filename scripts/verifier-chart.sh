#!/bin/sh
# Vérifie la chart : lint strict, puis rendu de trois profils (valeurs par défaut du homelab ; source de configuration « configmap » ;
# un seul PostgreSQL et un seul Redis sans placement par nœud) et contrôle que chaque rendu est du YAML complet avec les objets attendus.
# Exige helm et python3 avec PyYAML. Il n'y a plus de kustomize : la chart est la seule source du déploiement.
set -e
cd "$(dirname "$0")/.."
helm lint charts/guetteur --strict
rendu=$(mktemp)
trap 'rm -f "$rendu"' EXIT

verifier() {  # $1 = nom du profil, puis les options de helm
    nom=$1; shift
    helm template guetteur charts/guetteur -n guetteur "$@" > "$rendu"
    python3 - "$rendu" "$nom" <<'PY'
import sys, yaml
objets = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d]
genres = sorted({(d["kind"], d["metadata"]["name"]) for d in objets})
noms = {n for k, n in genres}
for attendu in ("guetteur", "thruk-frontal"):
    if attendu not in noms:
        sys.exit("profil %s : objet %s absent du rendu" % (sys.argv[2], attendu))
cm = [d for d in objets if d["kind"] == "ConfigMap" and d["metadata"]["name"].startswith("guetteur-configuration")]
if sys.argv[2] == "configmap" and not cm:
    sys.exit("profil configmap : aucun ConfigMap de configuration")
dashboards = [d for d in objets if d["kind"] == "ConfigMap" and d["metadata"].get("labels", {}).get("grafana_dashboard") == "1"]
if len(dashboards) != 3:
    sys.exit("profil %s : %d dashboards au lieu de 3" % (sys.argv[2], len(dashboards)))
print("profil %-10s : %d objets, dashboards 3" % (sys.argv[2], len(objets)))
PY
}

verifier defaut
verifier configmap --set configuration.source=configmap
verifier seul --set postgres.replicas=1 --set redis.replicas=1 --set guetteur.noeuds=null --set guetteur.nodeSelector.kubernetes\\.io/hostname=mbelfares \
    --set guetteur.replicas=2 --set frontal.replicas=1 --set 'guetteur.proprietes.partage\.mode=null' --set noms.postgres=postgres --set noms.redis=redis \
    --set postgres.storageClassName= --set redis.storageClassName=
echo "chart valide"
