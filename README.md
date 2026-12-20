# Guetteur

Guetteur est un **moteur de supervision** qui remplace un Shinken ancien. Il lit des fichiers de configuration au format
Nagios/Shinken, exécute les contrôles (NRPE, HTTP, TCP, SNMP, scripts), calcule l'état de chaque machine et de chaque service
(OK, WARNING, CRITICAL, UNKNOWN ; SOFT puis HARD), prévient quand cet état change, et s'affiche dans **Thruk** grâce au protocole
**Livestatus**. Java 25, Spring Boot 4.2, PostgreSQL, Redis.

![Architecture de Guetteur : quatre instances, un chef, des données partagées](docs/exploitation/architecture-guetteur.drawio.png)

*Quatre instances (`guetteur-0` à `guetteur-3`, trois sur `master` et une sur `mbelfares`) se partagent les hôtes ; Redis et PostgreSQL (trois pods chacun) sont communs. Le diagramme montre aussi le
chef (verrou Redis) et ce qu'il fait de plus. Source modifiable : [`docs/exploitation/architecture-guetteur.drawio`](docs/exploitation/architecture-guetteur.drawio).*

## Par où commencer

| Je veux… | Je lis |
|---|---|
| comprendre pourquoi Guetteur existe | [`docs/pourquoi-guetteur.md`](docs/pourquoi-guetteur.md) |
| savoir **tout ce que Guetteur sait faire** | [`docs/exploitation/fonctionnalites.md`](docs/exploitation/fonctionnalites.md) |
| comprendre l'architecture et le diagramme | [`docs/exploitation/guide-architecture-guetteur.md`](docs/exploitation/guide-architecture-guetteur.md) |
| installer, dimensionner, recetter | [`docs/exploitation/mise-en-service.md`](docs/exploitation/mise-en-service.md) |
| exploiter au quotidien | [`docs/exploitation/exploitation.md`](docs/exploitation/exploitation.md) |
| réagir à un incident | [`docs/exploitation/incidents.md`](docs/exploitation/incidents.md) |
| connaître les limites et ce qui manque | [`docs/exploitation/limites-et-manques.md`](docs/exploitation/limites-et-manques.md) |

## Documentation

### Manuel d'exploitation (`docs/exploitation/`)

Point d'entrée : [`docs/exploitation/README.md`](docs/exploitation/README.md).

| Document | Contenu |
|---|---|
| [`fonctionnalites.md`](docs/exploitation/fonctionnalites.md) | le catalogue de toutes les fonctions, avec réglage, valeur par défaut et renvoi au détail |
| [`mise-en-service.md`](docs/exploitation/mise-en-service.md) | prérequis, dimensionnement, installation (cluster ou machine), recette, migration depuis Shinken |
| [`exploitation.md`](docs/exploitation/exploitation.md) | ce qu'on surveille, changer la configuration, **mettre à jour** (ce qui est garanti ou non), sauvegarde, notifications, workers, sécurité, calendrier |
| [`incidents.md`](docs/exploitation/incidents.md) | un symptôme, une cause probable, une action |
| [`reference-parametres.md`](docs/exploitation/reference-parametres.md) | tous les paramètres, variables d'environnement, options de lancement, codes de sortie |
| [`limites-et-manques.md`](docs/exploitation/limites-et-manques.md) | ce qui manque ou est limité, par ordre de traitement |
| [`pannes-et-mises-a-jour.md`](docs/exploitation/pannes-et-mises-a-jour.md) | pannes provoquées, temps de retour, zéro downtime, mise à jour de Redis sous charge |
| [`limites-de-charge.md`](docs/exploitation/limites-de-charge.md) | jusqu'où monter le nombre de contrôles : 200 000 par minute mesurés sur le cluster, méthode et goulots |
| [`export-et-integrations.md`](docs/exploitation/export-et-integrations.md) | brancher un hyperviseur : CSV, journal des contrôles (alarmes, contre-alarmes), Kafka, NFS |
| [`metriques-et-dashboards.md`](docs/exploitation/metriques-et-dashboards.md) | métriques Prometheus, trois dashboards Grafana, alertes à brancher |
| [`configuration-nfs.md`](docs/exploitation/configuration-nfs.md) | les `.cfg` de supervision sur le NFS : où, comment les modifier et les publier, ce qui se passe si le NFS tombe |
| [`migration-ha.md`](docs/exploitation/migration-ha.md) | passer la prod sur la chart Helm avec PostgreSQL et Redis répliqués : bascule, restauration, retour arrière |
| [`supervision-homelab.md`](docs/exploitation/supervision-homelab.md) | machines, agents NRPE, ingresses et sondes de vivacité surveillés ; comment les étendre |
| [`guide-architecture-guetteur.md`](docs/exploitation/guide-architecture-guetteur.md) | lecture du diagramme, parcours d'un contrôle, SOFT et HARD, notifications, workers, comparaison avec Shinken |

Diagrammes (format draw.io, avec export PNG) :
[`architecture-guetteur`](docs/exploitation/architecture-guetteur.drawio) (quatre instances, verrou, données partagées) et
[`architecture-shinken`](docs/exploitation/architecture-shinken.drawio) (l'ancien outil, pour comparer).

### Fonctions détaillées (`docs/`)

| Document | Contenu |
|---|---|
| [`configuration-versionnee.md`](docs/configuration-versionnee.md) | configuration déposée sur un NAS, versions en base, activation à une date annoncée, retour arrière, endpoint HTTP |
| [`partage-de-charge.md`](docs/partage-de-charge.md) | deux instances ou plus : découpage statique, répartition dynamique, chef et présence |
| [`nrpe-interne.md`](docs/nrpe-interne.md) | le client NRPE intégré (sans processus), protocole et options |
| [`preuve-livestatus.md`](docs/preuve-livestatus.md) | validation de Thruk contre Livestatus ; à rejouer à chaque montée de version de Thruk |
| [`qualite.md`](docs/qualite.md) | SonarQube : lancer l'analyse, couverture, ce qui a été corrigé, points de sécurité revus |

### Mesures (`docs/`)

| Document | Contenu |
|---|---|
| [`mesure-exploitation.md`](docs/mesure-exploitation.md) | plugins, Livestatus, redémarrage, pannes de Redis et de PostgreSQL (2026-12-17) |
| [`mesure-20000.md`](docs/mesure-20000.md), [`mesure-100000.md`](docs/mesure-100000.md) | débit sur une machine (20 000 services ; 100 100 contrôles par minute) |
| [`mesure-100000-k8s.md`](docs/mesure-100000-k8s.md), [`mesure-200000-k8s.md`](docs/mesure-200000-k8s.md) | débit sur le cluster (100 100 puis 200 200 contrôles par minute avec deux Guetteur) |

### Conception et plans (`docs/superpowers/`)

| Conception | Plan |
|---|---|
| [`2026-12-08-guetteur-design.md`](docs/superpowers/specs/2026-12-08-guetteur-design.md) (la conception d'ensemble) | [`fonctions-thruk`](docs/superpowers/plans/2026-12-08-fonctions-thruk.md), [`preuve-livestatus`](docs/superpowers/plans/2026-12-08-preuve-livestatus.md), [`vingt-mille-controles`](docs/superpowers/plans/2026-12-08-vingt-mille-controles.md), [`workers-et-secours`](docs/superpowers/plans/2026-12-08-workers-et-secours.md) |
| [`2026-12-11-partage-de-charge-design.md`](docs/superpowers/specs/2026-12-11-partage-de-charge-design.md) | [`partage-de-charge`](docs/superpowers/plans/2026-12-11-partage-de-charge.md) |
| [`2026-12-15-repartition-dynamique-design.md`](docs/superpowers/specs/2026-12-15-repartition-dynamique-design.md) | |
| [`2026-12-18-configuration-versionnee-design.md`](docs/superpowers/specs/2026-12-18-configuration-versionnee-design.md) | [`configuration-versionnee`](docs/superpowers/plans/2026-12-18-configuration-versionnee.md) |

[`CLAUDE.md`](CLAUDE.md) donne les commandes et les repères du dépôt aux assistants de programmation.

## Démarrage rapide

Prérequis : le **JDK 25 complet** pour Maven (le JDK de `JAVA_HOME` peut être plus ancien, voir `CLAUDE.md`).

```bash
mvn test                      # plus de 400 tests
mvn verify -Pcouverture       # avec la couverture JaCoCo (voir docs/qualite.md pour SonarQube)
mvn package                   # jar : target/guetteur-0.0.1-SNAPSHOT.jar
mvn spring-boot:run           # Guetteur de démonstration : un hôte, un service, Livestatus sur 127.0.0.1:6558

java -jar target/guetteur-0.0.1-SNAPSHOT.jar --verifier charts/guetteur/files/configuration        # valide une configuration sans rien lancer
```

Par défaut rien n'est exécuté (`guetteur.execution.active=false`), la base est en mémoire (H2) et il n'y a pas de Redis : ce sont les
réglages d'un essai. Livestatus n'a ni authentification ni chiffrement : il écoute sur `127.0.0.1` seulement.

Outils de développement : `scripts/lancer.sh` (lancement avec relance sur le code 75), `scripts/generer-config.py` (20 000 services
fictifs), `outils/graphes.sh` (InfluxDB et Grafana), `outils/configtool.sh` et `outils/rapports.sh` (Thruk), `outils/workers-locaux.sh`
(workers d'essai), `outils/charge-k8s.sh` (essai de charge sur le cluster). Détail : [`CLAUDE.md`](CLAUDE.md) et
[`docs/exploitation/fonctionnalites.md`](docs/exploitation/fonctionnalites.md), section 12.

## Structure du dépôt

| Chemin | Contenu |
|---|---|
| `src/main/java/com/homelab/guetteur/` | le code : `config` (lecture des `.cfg`), `execution` (ordonnanceur, plugins, NRPE), `alerte` (notifications, oscillations, dépendances), `livestatus`, `suivi` (états, journal, commentaires), `repartition` (partage de charge), `secours`, `distant` (workers), `versionnee` (configuration versionnée), `export` (CSV, Kafka), `metriques` (Prometheus), `mesures` (InfluxDB) |
| `src/test/` | les tests (JUnit 5) |
| `charts/guetteur/` | chart Helm lue par Argo CD : manifestes, `files/configuration/*.cfg` de la supervision du homelab, `files/dashboards/*.json` (Grafana) ([`README`](charts/guetteur/README.md)) |
| `thruk/` | image de Thruk voisin |
| `scripts/`, `outils/` | lancement, génération de charge, Secrets, Thruk, workers, graphes |
| `.gitea/workflows/` | `ci.yaml` (tests par branche), `deploy.yaml` (image et manifestes sur `main`) |
| `docs/` | toute la documentation (ci-dessus) |

## Déploiement

Dépôt `https://gitea.homelab.local/spring-boot/guetteur.git`. Autre voie d'installation : le chart Helm ([`charts/guetteur`](charts/guetteur/README.md)). Un push sur `main` construit deux images
(`registry.homelab.local/spring-boot/guetteur` et `guetteur-thruk`), réécrit les manifestes et Argo CD synchronise l'espace de noms
`guetteur`. Interface : `http://guetteur.homelab.local` (Thruk). Détail et chaîne complète :
[`docs/exploitation/mise-en-service.md`](docs/exploitation/mise-en-service.md), section 4. Ce que la mise à jour garantit ou non :
[`docs/exploitation/exploitation.md`](docs/exploitation/exploitation.md), section 4.
