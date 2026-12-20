#!/bin/sh
# Test de charge de Guetteur sur le cluster (namespace jetable guetteur-charge, nœud mbelfares).
#   outils/charge-k8s.sh demarrer [APPLICATIONS [REPLICAS]]   crée le namespace, la base, Redis, les cibles factices et Guetteur
#   outils/charge-k8s.sh bilan      derniers bilans de chaque Guetteur et CPU des pods
#   outils/charge-k8s.sh arreter    met Guetteur à zéro réplica (le namespace reste, pour relire les journaux)
# 910 applications font 100 100 contrôles par minute (défaut, 1 réplica) ; 1820 et 2 réplicas : 200 200 par minute, 100 100 par
# pod. Le nœud sera chargé pendant le test : prévenir avant de le lancer.
set -e
cd "$(dirname "$0")/.."
ns=guetteur-charge

case "${1:-}" in
demarrer)
    # image déployée : dépôt et étiquette de images.guetteur dans la chart
    image=$(awk '/^images:/{i=1} i&&/^  guetteur:/{g=1;next} g&&/depot:/{d=$2} g&&/etiquette:/{gsub(/"/,"",$2);print d":"$2;exit}' charts/guetteur/values.yaml)
    [ -n "$image" ] || { echo "image introuvable dans charts/guetteur/values.yaml" >&2; exit 1; }
    kubectl get ns "$ns" >/dev/null 2>&1 || kubectl create ns "$ns"
    kubectl -n "$ns" get secret gitea-registry >/dev/null 2>&1 ||
        kubectl -n guetteur get secret gitea-registry -o json |
        jq 'del(.metadata.namespace,.metadata.uid,.metadata.resourceVersion,.metadata.creationTimestamp,.metadata.annotations,.metadata.ownerReferences,.metadata.labels)' |
        kubectl -n "$ns" create -f -
    kubectl -n "$ns" get secret charge-secrets >/dev/null 2>&1 ||
        kubectl -n "$ns" create secret generic charge-secrets --from-literal=base-motdepasse="$(openssl rand -hex 16)"
    kubectl -n "$ns" create configmap generateur --from-file=scripts/generer-config.py --from-file=k8s-charge/cibles.py \
        --dry-run=client -o yaml | kubectl apply -f -
    applications=${2:-910}
    replicas=${3:-1}
    # l'ancien Deployment (avant le partage) ne doit pas rester à côté du StatefulSet
    kubectl -n "$ns" delete deploy guetteur --ignore-not-found
    sed -e "s#GUETTEUR_IMAGE#$image#" -e "s#APPLICATIONS#$applications#g" -e "s#REPLICAS#$replicas#g" \
        k8s-charge/charge.yaml | kubectl apply -f -
    kubectl -n "$ns" scale sts/guetteur --replicas="$replicas"
    echo "Image : $image, $applications applications, $replicas réplica(s). Suivi : outils/charge-k8s.sh bilan"
    ;;
bilan)
    kubectl -n "$ns" get pods -o wide
    for pod in $(kubectl -n "$ns" get pods -l app=guetteur -o name); do
        echo "--- $pod ---"
        kubectl -n "$ns" logs "$pod" -c guetteur --tail=${2:-8} 2>&1 | cut -c1-260
        kubectl -n "$ns" exec "$pod" -c guetteur -- sh -c 'grep -E "usage_usec|nr_throttled" /sys/fs/cgroup/cpu.stat'
    done
    ;;
arreter)
    kubectl -n "$ns" scale sts/guetteur --replicas=0
    ;;
*)
    echo "usage : $0 demarrer|bilan|arreter" >&2
    exit 1
    ;;
esac
