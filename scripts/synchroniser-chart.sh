#!/bin/sh
# Les .cfg de supervision et les dashboards vivent dans k8s/ (source de vérité, lue par kustomize et Argo CD) ; un chart ne peut lire
# que ses propres fichiers : ce script les copie dans charts/guetteur/files/.
# Usage : scripts/synchroniser-chart.sh            copie
#         scripts/synchroniser-chart.sh --verifier  ne copie rien, échoue (code 1) si les copies diffèrent
set -e
cd "$(dirname "$0")/.."
chart=charts/guetteur/files
if [ "${1:-}" = "--verifier" ]; then
    diff -r k8s/configuration "$chart/configuration" && diff -r k8s/dashboards "$chart/dashboards" \
        && echo "chart synchronisé" && exit 0
    echo "chart pas à jour : lancer scripts/synchroniser-chart.sh" >&2
    exit 1
fi
mkdir -p "$chart/configuration" "$chart/dashboards"
rm -f "$chart"/configuration/*.cfg "$chart"/dashboards/*.json
cp k8s/configuration/*.cfg "$chart/configuration/"
cp k8s/dashboards/*.json "$chart/dashboards/"
echo "chart synchronisé avec k8s/"
