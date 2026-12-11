#!/bin/sh
# Test de charge de Guetteur sur le cluster (namespace jetable guetteur-charge, nœud mbelfares).
#   outils/charge-k8s.sh demarrer   crée le namespace, la base, Redis, les cibles factices et Guetteur
#   outils/charge-k8s.sh bilan      derniers bilans de Guetteur et CPU du pod
#   outils/charge-k8s.sh arreter    met Guetteur à zéro réplica (le namespace reste, pour relire les journaux)
# 100 100 contrôles par minute pendant que le test tourne : prévenir avant de le lancer, le nœud sera chargé.
set -e
cd "$(dirname "$0")/.."
ns=guetteur-charge

case "${1:-}" in
demarrer)
    image=$(grep -o 'registry.homelab.local/spring-boot/guetteur:[0-9a-f]*' k8s/statefulset.yaml | head -1)
    [ -n "$image" ] || { echo "image introuvable dans k8s/statefulset.yaml" >&2; exit 1; }
    kubectl get ns "$ns" >/dev/null 2>&1 || kubectl create ns "$ns"
    kubectl -n "$ns" get secret gitea-registry >/dev/null 2>&1 ||
        kubectl -n guetteur get secret gitea-registry -o json |
        jq 'del(.metadata.namespace,.metadata.uid,.metadata.resourceVersion,.metadata.creationTimestamp,.metadata.annotations,.metadata.ownerReferences,.metadata.labels)' |
        kubectl -n "$ns" create -f -
    kubectl -n "$ns" get secret charge-secrets >/dev/null 2>&1 ||
        kubectl -n "$ns" create secret generic charge-secrets --from-literal=base-motdepasse="$(openssl rand -hex 16)"
    kubectl -n "$ns" create configmap generateur --from-file=scripts/generer-config.py --from-file=k8s-charge/cibles.py \
        --dry-run=client -o yaml | kubectl apply -f -
    sed "s#GUETTEUR_IMAGE#$image#" k8s-charge/charge.yaml | kubectl apply -f -
    kubectl -n "$ns" scale deploy/guetteur --replicas=1
    echo "Image : $image. Suivi : outils/charge-k8s.sh bilan"
    ;;
bilan)
    kubectl -n "$ns" get pods -o wide
    kubectl -n "$ns" logs deploy/guetteur -c guetteur --tail=${2:-8} 2>&1 | cut -c1-260
    kubectl -n "$ns" exec deploy/guetteur -c guetteur -- sh -c 'grep -E "usage_usec|nr_throttled" /sys/fs/cgroup/cpu.stat'
    ;;
arreter)
    kubectl -n "$ns" scale deploy/guetteur --replicas=0
    ;;
*)
    echo "usage : $0 demarrer|bilan|arreter" >&2
    exit 1
    ;;
esac
