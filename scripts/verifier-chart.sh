#!/bin/sh
# Vérifie la chart : lint strict, puis rendu de trois profils (valeurs par défaut du homelab ; source de configuration « configmap » ;
# un seul PostgreSQL et un seul Redis sans placement par nœud) et contrôle que chaque rendu est du YAML complet avec les objets attendus.
# Exige helm et python3 avec PyYAML. Il n'y a plus de kustomize : la chart est la seule source du déploiement.
set -e
cd "$(dirname "$0")/.."
helm lint charts/guetteur --strict

# Le fichier de référence des values (values-reference.yaml) doit rester exact : mêmes valeurs que values.yaml, toutes les clés lues par les
# templates, et un commentaire juste avant chaque clé.
python3 - <<'PY'
import glob, re, sys, yaml
dossier = "charts/guetteur/"
defauts = yaml.safe_load(open(dossier + "values.yaml"))
reference = yaml.safe_load(open(dossier + "values-reference.yaml"))
if defauts != reference:
    def ecarts(a, b, chemin=""):
        if isinstance(a, dict) and isinstance(b, dict):
            for k in sorted(set(a) | set(b)):
                if k not in a: yield chemin + k + " (seulement dans values-reference.yaml)"
                elif k not in b: yield chemin + k + " (seulement dans values.yaml)"
                else: yield from ecarts(a[k], b[k], chemin + k + ".")
        elif a != b:
            yield chemin.rstrip(".") + " : values.yaml=%r, values-reference.yaml=%r" % (a, b)
    sys.exit("values-reference.yaml diffère de values.yaml :\n  " + "\n  ".join(ecarts(defauts, reference)))
def existe(d, chemin):
    for p in chemin.split("."):
        if not isinstance(d, dict) or p not in d:
            return False
        d = d[p]
    return True
lues = set()
for t in glob.glob(dossier + "templates/*"):
    lues.update(re.findall(r"\.Values\.([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)", open(t).read()))
manquantes = sorted(c for c in lues if not existe(reference, c))
if manquantes:
    sys.exit("clés lues par les templates et absentes de values-reference.yaml : %s" % manquantes)
lignes = open(dossier + "values-reference.yaml").read().split("\n")
sans_doc = [str(i + 1) + " : " + l.strip() for i, l in enumerate(lignes)
            if re.match(r"^\s*[A-Za-z0-9_./-]+:( |$)", l) and not (i > 0 and lignes[i - 1].lstrip().startswith("#"))]
if sans_doc:
    sys.exit("clés sans commentaire juste avant, dans values-reference.yaml :\n  " + "\n  ".join(sans_doc))
print("values-reference.yaml : %d clés lues par les templates, toutes documentées, identique à values.yaml" % len(lues))
PY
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
helm template guetteur charts/guetteur -n guetteur > "$rendu"
helm template guetteur charts/guetteur -n guetteur -f charts/guetteur/values-reference.yaml | diff -q "$rendu" - >/dev/null \
    || { echo "le rendu avec values-reference.yaml diffère du rendu par défaut" >&2; exit 1; }
echo "rendu avec values-reference.yaml identique au rendu par défaut"
verifier configmap --set configuration.source=configmap
verifier seul --set postgres.replicas=1 --set redis.replicas=1 --set guetteur.noeuds=null --set guetteur.nodeSelector.kubernetes\\.io/hostname=mbelfares \
    --set guetteur.replicas=2 --set frontal.replicas=1 --set 'guetteur.proprietes.partage\.mode=null' --set noms.postgres=postgres --set noms.redis=redis \
    --set postgres.storageClassName= --set redis.storageClassName=
echo "chart valide"
