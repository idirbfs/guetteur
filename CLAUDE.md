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

## Pile locale complète (WSL)

```bash
scripts/generer-config.py                 # 2 000 hôtes et 20 000 services fictifs dans exemples/charge
scripts/lancer.sh [répertoire]            # Guetteur ; accès base, Redis et mesures dans ~/.config/guetteur/env
outils/graphes.sh [arreter]               # InfluxDB et Grafana (conteneurs, boucle locale)
outils/configtool.sh                      # Config Tool de Thruk sur /srv/guetteur/conf ; à relancer après un build
outils/rapports.sh                        # rapports PDF de Thruk
```

## Workers et secours

`outils/workers-locaux.sh [zone]` prépare certificat et jetons d'essai et affiche la commande d'un worker. Une zone
(`poller_tag`) exige `guetteur.workers.port` et, sur l'hôte témoin, le service « zone <nom> » avec
`active_checks_enabled 0`. `guetteur.secours.actif=true` : la seconde instance attend le verrou Redis.

Ne pas reconstruire le jar sous un Guetteur en marche : le rechargement échoue (`UncheckedIOException`).
Tests avec un vrai Redis : `mvn test -Dtest.redis.url=redis://127.0.0.1:6379/15`.
Tests avec un vrai démon NRPE : `mvn test -Dtest.nrpe=127.0.0.1:5666`. `check_nrpe` est exécuté en interne (`docs/nrpe-interne.md`).
Maven exige le JDK 25 complet : `~/.local/jdk25dl/jdk-25.0.5.1+2` (celui de `JAVA_HOME` est le 21).

## Cluster local (minikube, profil `guetteur`)

Toujours utiliser le kubeconfig dédié : `~/.kube/config` pointe vers un autre cluster.

```bash
export KUBECONFIG=~/.kube/config-guetteur
minikube start -p guetteur
docker build -t guetteur:local . && minikube -p guetteur image load guetteur:local
kubectl apply -f outils/minikube/deployment.yaml && kubectl rollout restart deploy/guetteur
kubectl port-forward --address 127.0.0.1 deploy/guetteur 6558:6558   # Thruk lit alors 127.0.0.1:6558
minikube stop -p guetteur
```

## Partage de charge (deux Guetteur)

`guetteur.partage.total=2` : chaque instance ne garde que ses hôtes (`_REPLICA` sur l'hôte, sinon hash du nom), sa clé Redis
est suffixée de l'indice et la base porte une colonne `replica`. Vérifier un découpage : `--verifier REPERTOIRE 2`. Voir
`docs/partage-de-charge.md`. Sur le cluster : StatefulSet `guetteur` (2 réplicas) et Thruk frontal (`thruk-frontal`) ; le
Secret `guetteur-secrets` doit avoir la clé `thruk-cle`.

Mode dynamique (`guetteur.partage.mode=dynamique`, Redis obligatoire) : un chef (verrou Redis) répartit les hôtes entre les réplicas
vivants selon la charge par heure de la semaine, sans étiquette (`_REPLICA` devient un épinglage). Un changement d'affectation
s'applique à chaud (pas de redémarrage ; le code 75 n'est qu'un repli si l'application échoue). RESTART_PROGRAM recharge
aussi la configuration à chaud. Un réplica sans Redis cesse de contrôler après `guetteur.partage.isolement` (10 s). Voir
`docs/partage-de-charge.md`, section « Répartition dynamique ».

## Configuration versionnée

`guetteur.versionnee.racine` (un NAS, un dossier par application) : chaque version des `.cfg` est enregistrée en base, activée
à la date annoncée par l'application (`POST /configuration/annonces`), avec retour arrière. Désactivée par défaut. Paquet
`com.homelab.guetteur.versionnee`, câblage dans `ConfigurationVersionnee`. Voir `docs/configuration-versionnee.md` et les
réglages `guetteur.versionnee.*` de `application.properties`.

## Configuration sur le NFS

Depuis le 2026-12-19 la chart lit les `.cfg` sur le NFS (`configuration.source: nfs`, configuration versionnée) : `laptop:/mnt/backups/guetteur-config/homelab/`.
Source de vérité : `charts/guetteur/files/configuration/` ; `scripts/publier-configuration.sh` les publie. `docs/exploitation/configuration-nfs.md`.

## Chart Helm

`charts/guetteur` est la seule source du déploiement (kustomize et `k8s/` retirés le 2026-12-20) ; les `.cfg` sont dans `charts/guetteur/files/configuration/`, les dashboards dans `charts/guetteur/files/dashboards/`.
Après toute modification de la chart : `scripts/verifier-chart.sh` (lint strict et rendu de trois profils). Toute value est documentée dans `charts/guetteur/values-reference.yaml`, qui doit rester identique à `values.yaml` (même script). Détail : `charts/guetteur/README.md` (dont la réplication : `--set postgres.replicas=3 --set redis.replicas=3`, PostgreSQL sous Patroni/Spilo, Redis avec sentinelles).

## Qualité

`docs/qualite.md` : analyse SonarQube (`mvn verify -Pcouverture`, `sonar-project.properties`), règles respectées (complexité cognitive
sous 16, pas de littéral dupliqué trois fois, littéral à gauche des comparaisons), points de sécurité revus (`// NOSONAR` avec raison).
Tout réglage va dans `src/main/resources/application.properties` avec son commentaire : `ProprietesCoherenceTest` l'exige et compare
les valeurs écrites aux défauts du code.

## Architecture du code

Paquets par fonctionnalité sous `com.homelab.guetteur`. Le modèle de données de la supervision (`Donnees`, `Ligne`, `Table`, `Periode`) est dans `modele`, qui ne dépend que de `config` ; `livestatus` est un adaptateur
(serveur, requêtes, `CommandesExternes`) au-dessus de `execution`, `alerte`, `suivi` et `modele`. La racine (`GuetteurApplication`, `Configuration*`) câble tout et n'est importée par personne.
`ArchitectureTest` lit les imports du code et refuse : un cycle entre paquets, un `modele` qui dépend d'autre chose que `config`, un import de la racine.

## Exports, métriques, dashboards

`guetteur.export.dossier` : instantané `services[-N].csv` (`export/ExportCsv`) et journal `controles[-N]-AAAA-MM-JJ.csv`
(`export/JournalControles`, un observateur de `Traitement`). `guetteur.kafka.serveurs` : un message JSON par contrôle
(`export/KafkaControles`, envoi asynchrone par une file bornée). `guetteur.metriques.port` : `GET /metrics` Prometheus
(`metriques/MetriquesPrometheus`, `ServeurMetriques`, `Activite`). Dashboards Grafana dans `charts/guetteur/files/dashboards/*.json` (ConfigMap étiqueté
`grafana_dashboard`), collecte par `charts/guetteur/templates/podmonitor.yaml`. `GET /ready` (même port) est la `readinessProbe` du StatefulSet : `metriques/Disponibilite`,
prête après `min(objets, 3)` résultats traités, acquise une fois ; avec `minReadySeconds`, elle fait attendre la mise à jour. Une nouvelle métrique : test dans `MetriquesPrometheusTest` d'abord. Vérifier la
syntaxe PromQL d'un dashboard contre le Prometheus du cluster avant de pousser. Voir `docs/exploitation/` (catalogue :
`fonctionnalites.md`).

## Cluster du homelab (Argo CD)

Dépôt `https://gitea.homelab.local/spring-boot/guetteur.git`, même chaîne que APP0000 : `ci.yaml` (tests par Kaniko sur
chaque branche sauf `main`), `deploy.yaml` (push sur `main` : image `registry.homelab.local/spring-boot/guetteur:<sha>`,
réécriture de `charts/guetteur/templates/guetteur.yaml` et `charts/guetteur/templates/thruk-frontal.yaml`) ; l'application Argo `guetteur` (namespace `guetteur`) est déclarée dans l'app root,
dépôt `homelab/argocd`, fichier `guetteur.yaml`. Argo lit depuis le 2026-12-19 la chart Helm `charts/guetteur` (`values.yaml`, PostgreSQL et Redis répliqués ; `docs/exploitation/migration-ha.md`) ;
le manifeste minikube est dans `outils/minikube/`. L'espace de noms `guetteur` contient PostgreSQL et Redis
(StatefulSet), Guetteur et Thruk (deux conteneurs du même pod : Livestatus reste sur `127.0.0.1`, sans Service). `deploy.yaml`
construit deux images : `guetteur` et `guetteur-thruk` (dossier `thruk/`). Avant la première synchronisation, hors de Git :
`KUBECONFIG=~/.kube/config-homelab scripts/secrets-k8s.sh` crée le Secret `guetteur-secrets` (mots de passe base, Redis,
Thruk). Interface : `kubectl -n guetteur port-forward svc/thruk 8080:80`, utilisateur `thrukadmin`. Livestatus pour un Thruk
extérieur : `kubectl -n guetteur port-forward --address 127.0.0.1 deploy/guetteur 6558:6558`.

## Tickets et tableau de projet

Suivi sur Gitea : tickets de `spring-boot/guetteur` (jalons 1 à 9, étiquettes `type/`, `zone/`, `priorite/`, `complexite/`, `estimation/`) et tableau d'organisation
« Guetteur — Supervision » (https://gitea.homelab.local/spring-boot/-/projects/4) : À trier → Prêt → En cours → En revue → Terminé. Même convention que APP0000 : une branche par ticket
(`type/sujet`), chaque commit cite son ticket (`Refs #n`), la pull request le ferme. Les tickets ouverts viennent de `docs/exploitation/limites-et-manques.md` et des essais de charge.

