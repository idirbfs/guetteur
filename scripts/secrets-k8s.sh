#!/bin/sh
# Crée le Secret « guetteur-secrets » de l'espace de noms guetteur (mots de passe de PostgreSQL, Redis et Thruk, clé des backends http de Thruk).
# Il n'est pas dans Git : Argo CD ne le gère pas et ne l'écrase pas. À lancer une fois, avant la première synchronisation.
# Usage : KUBECONFIG=~/.kube/config-homelab scripts/secrets-k8s.sh
# Le mot de passe de « thrukadmin » est affiché une seule fois ; le noter.
set -e
ns=guetteur
if kubectl -n "$ns" get secret guetteur-secrets >/dev/null 2>&1; then
    echo "Le Secret guetteur-secrets existe déjà dans $ns : rien à faire." >&2
    exit 1
fi
kubectl get ns "$ns" >/dev/null 2>&1 || kubectl create ns "$ns"

base=$(openssl rand -hex 24)
redis=$(openssl rand -hex 24)
thruk=$(openssl rand -hex 12)
# Clé que le Thruk frontal présente aux Thruk voisins (backends http) : jamais affichée
cle=$(openssl rand -hex 24)
htpasswd="thrukadmin:$(openssl passwd -apr1 "$thruk")"

kubectl -n "$ns" create secret generic guetteur-secrets \
    --from-literal=base-motdepasse="$base" \
    --from-literal=redis-motdepasse="$redis" \
    --from-literal=redis-url="redis://:$redis@redis:6379/0" \
    --from-literal=thruk-htpasswd="$htpasswd" \
    --from-literal=thruk-cle="$cle"
echo "Thruk : utilisateur thrukadmin, mot de passe $thruk"
