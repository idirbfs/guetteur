# CLAUDE.md

Guetteur : moteur de supervision qui remplace un Shinken ancien et s'affiche dans Thruk par Livestatus.
Java 25, Spring Boot 4.2, paquet racine `com.homelab.guetteur`. Code, commentaires et messages en français.

Conception : `docs/superpowers/specs/2026-12-08-guetteur-design.md`.

## Commandes

```bash
mvn test
mvn package
mvn spring-boot:run
```

Livestatus n'a ni authentification ni chiffrement : le port reste lié à `127.0.0.1` par défaut.

## Cluster local (minikube, profil `guetteur`)

Toujours utiliser le kubeconfig dédié : `~/.kube/config` pointe vers un autre cluster.

```bash
export KUBECONFIG=~/.kube/config-guetteur
minikube start -p guetteur
docker build -t guetteur:local . && minikube -p guetteur image load guetteur:local
kubectl apply -f k8s/local.yaml && kubectl rollout restart deploy/guetteur
kubectl port-forward --address 127.0.0.1 deploy/guetteur 6558:6558   # Thruk lit alors 127.0.0.1:6558
minikube stop -p guetteur
```
