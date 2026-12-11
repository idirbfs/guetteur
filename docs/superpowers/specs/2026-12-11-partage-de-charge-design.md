# Partage de charge entre deux Guetteur

Date : 2026-12-11. Conception, pas encore construite.

## Intention

Deux pods Guetteur complets se partagent les hôtes supervisés. Chacun ordonnance, exécute, garde les états, notifie et sert
son propre Livestatus pour sa moitié. Certains hôtes doivent tourner sur un réplica précis, parce qu'ils ne sont joignables
que depuis le réseau de celui-ci (le réseau de son nœud). Une étiquette dans la configuration l'impose.

## Objectifs, hors-objectifs, contre-objectifs

Objectifs :
- Un seul jeu de fichiers de configuration, lu par les deux pods ; chaque pod ne garde que ses hôtes.
- Un hôte et tous ses services vivent sur le même réplica.
- Thruk affiche les deux moitiés comme une seule supervision, sans objet en double.
- Un découpage invalide (dépendance ou parent d'un hôte de l'autre moitié, étiquette hors bornes) est refusé au démarrage et
  par `--verifier`, avec le nom de l'objet fautif.
- Sans réglage (`guetteur.partage.total` à 1), le comportement actuel ne change pas.

Hors-objectifs :
- Haute disponibilité : si un pod tombe, sa moitié n'est plus supervisée jusqu'à son retour. Le secours par verrou Redis
  (`guetteur.secours`) pourra s'ajouter par moitié ; il n'est pas traité ici.
- Plus de deux réplicas, ou rééquilibrage à chaud : `total` est fixé par le déploiement.
- Reprise des états existants : après le passage à deux moitiés, les états repartent de zéro (les 39 services de l'infra
  sont revérifiés en 5 minutes au plus).
- Partage des contrôles d'un même hôte entre deux réplicas.

Contre-objectif : exposer Livestatus au réseau du cluster. Il n'a ni authentification ni chiffrement, et il accepte des
commandes (acquittements, arrêt des notifications). Le cluster tourne sous Flannel, qui n'applique pas les NetworkPolicy
(`k8s/reseau.yaml` n'y protège donc rien aujourd'hui) : Livestatus reste sur `127.0.0.1`.

## Contraintes

- Livestatus reste lié à `127.0.0.1` (règle du projet).
- Le code, les commentaires et les messages sont en français ; le travail se fait en TDD.
- Un service Livestatus porte les colonnes de son hôte : l'hôte et ses services ne se séparent pas.
- Redis (une clé de hash par défaut, `guetteur:etats`) et PostgreSQL sont partagés par les deux pods.
- Le registre d'images n'est digne de confiance que sur `mbelfares` ; le placement des pods sur d'autres nœuds exige de
  l'installer d'abord (hors de ce travail : voir « Placement »).

## Approches considérées

1. **Filtre dans Guetteur (retenue).** Chaque pod charge toute la configuration puis ne garde que ses hôtes. Une seule source
   de vérité, validation du découpage par le même code au démarrage et dans `--verifier`, un seul ConfigMap. Coût : du code
   Java et la relecture de ce qui supprime ou lit des objets inconnus.
2. **Configuration découpée avant le déploiement.** Un script produit deux ConfigMaps, sans code Java. Une dépendance entre
   les deux moitiés disparaîtrait sans erreur, et la règle de découpage vivrait hors de Guetteur.
3. **Un serveur et des workers par zone.** Existe déjà (`poller_tag`) et règle l'accès réseau, mais le serveur reste seul à
   ordonnancer, garder les états et répondre à Thruk : ce n'est pas le partage de charge demandé.

Pour Thruk : Livestatus des deux pods sur l'IP du pod, derrière une NetworkPolicy, est écarté (Flannel). Retenu : chaque pod
garde son Thruk voisin sur `127.0.0.1:6558`, comme aujourd'hui, et un **Thruk frontal** agrège les deux par des backends de
type `http` (Thruk interroge Thruk avec une clé secrète). Livestatus n'est jamais exposé.

## Conception

### Règle de découpage

`Partage.restreindre(Configuration, indice, total)` renvoie la configuration réduite à l'indice donné (0 à `total - 1`).

- **Propriétaire d'un hôte** : la variable personnalisée `_REPLICA` de l'hôte si elle existe (entier de 0 à `total - 1`),
  sinon `floorMod(nom.hashCode(), total)` sur le nom d'hôte en minuscules (`String.hashCode` est défini par la
  spécification Java : stable d'une exécution à l'autre).
- `_REPLICA` suit l'héritage de `use` : un modèle l'affecte à tout un groupe d'hôtes. Posée sur un service, elle est refusée
  (« poser _REPLICA sur l'hôte »). Valeur non entière ou hors bornes : refusée.
- Un service suit son hôte.
- Gardés : les hôtes et services du pod ; les groupes d'hôtes et de services avec leurs seuls membres du pod (un groupe vide
  reste défini) ; les escalades et dépendances dont les deux objets sont au pod. Entiers : contacts, groupes de contacts,
  périodes, commandes, ressources.
- **Refus** (avec `total` supérieur à 1) : une dépendance, ou un parent d'hôte, entre deux hôtes de propriétaires
  différents. Message : les deux objets et leurs propriétaires. L'utilisateur y répond en les étiquetant ensemble.
- Un hôte du pod dont un parent a un autre propriétaire : même refus.

### Réglages

`guetteur.partage.total` (1 par défaut : désactivé) et `guetteur.partage.indice`. La valeur `auto` lit l'ordinal à la fin du
nom d'hôte du pod (`guetteur-1` donne 1), ce qui évite un script de démarrage. `indice` hors de 0 à `total - 1` : arrêt avec
un message. Le filtre s'applique dans le bean `Donnees` et dans `Verification` (qui vérifie aussi que chaque hôte a un
propriétaire valide, quel que soit l'indice).

### États, base, notifications

- **Redis** : la clé devient `guetteur.redis.cle` suffixée de `:` et de l'indice dès que `total` dépasse 1 (`guetteur:etats:0`,
  `guetteur:etats:1`). Raison : `Sauvegarde.restaurer` supprime du hash les clés que sa configuration ne connaît pas ; avec
  une clé commune, chaque pod effacerait les états de l'autre. La clé `\u0001statut` (drapeaux généraux de Thruk) devient aussi
  propre à chaque pod, ce qui est voulu : une commande Thruk « désactiver les notifications » part à un backend.
- **PostgreSQL** : une base partagée. Les événements portent déjà hôte et service ; chaque pod n'écrit que les siens. La purge
  par date (`delete from evenement where instant < ?`) est idempotente, donc sans danger à deux. Acquittements, downtimes et
  commentaires : à relire (voir « À vérifier par le réalisateur »).
- **Notifications** : chaque pod notifie pour ses objets seulement, avec les mêmes contacts.
- **Workers et zones** : inchangés, par pod.

### Déploiement Kubernetes

- `guetteur` passe de Deployment à **StatefulSet** à 2 réplicas (nom stable `guetteur-0` et `guetteur-1`, donc indice stable),
  `serviceName` d'un Service sans adresse de cluster (`guetteur`), stratégie de mise à jour `RollingUpdate`
  avec `partition` ou `OnDelete` à choisir par le réalisateur. Chaque pod garde Guetteur et son Thruk voisin.
- `GUETTEUR_PARTAGE_TOTAL=2`, `GUETTEUR_PARTAGE_INDICE=auto`, `redis.cle` inchangé (suffixé par le code).
- Un **Deployment `thruk` frontal** (l'image `guetteur-thruk`, une autre configuration) avec deux backends `http` vers
  `guetteur-0.guetteur` et `guetteur-1.guetteur` (port 8080). Le Service `thruk` et l'Ingress `guetteur.homelab.local`
  pointent vers lui, plus vers les Thruk voisins. Les Thruk voisins restent joignables par leur nom pour le frontal ;
  mot de passe et clé secrète viennent du Secret `guetteur-secrets` (hors de Git, `scripts/secrets-k8s.sh`).
- **Placement** : sans règle, les deux pods vont sur `mbelfares` (seul nœud où le registre est digne de confiance), donc
  même réseau. Un accès réseau propre à un réplica exige un nœud distinct : étape à part (confiance du registre sur le
  nœud voulu, puis anti-affinité). Cette conception fournit le mécanisme d'étiquette ; elle ne place pas encore les pods.

### Risque à lever par un essai

Les backends `http` de Thruk (Thruk qui interroge un autre Thruk, par clé secrète) sont la seule voie qui garde Livestatus sur
`127.0.0.1`. Avant tout le reste, un essai jetable avec deux Thruk voisins et un frontal doit montrer que les deux moitiés
s'affichent, qu'un acquittement part au bon backend et que les graphes (PNP, Grafana) restent utilisables. Si l'essai échoue,
la partie Thruk revient à la discussion ; le filtre et les états ne changent pas.

## À vérifier par le réalisateur

- Tout code qui supprime ou purge des objets inconnus, hors `Sauvegarde.restaurer` (relire `Suivi`, `Base`, `Journal`,
  `CommandesExternes`) : commentaires, acquittements et downtimes d'un hôte de l'autre moitié ne doivent être ni lus
  ni effacés.
- Test d'intégration : deux instances du même programme (indices 0 et 1) sur une configuration commune, une base et un
  Redis communs ; chacune ne voit que ses hôtes, aucune n'efface les états de l'autre.
- Thruk frontal : la syntaxe exacte des backends `http` et de la clé secrète (selon la version de Thruk de l'image).

## Choix du rédacteur (à relire)

- Étiquette `_REPLICA` sur l'hôte (héritée par `use`), pas de nouveau mot de la configuration.
- Hôte propriétaire par `hashCode` du nom, pas par plage d'adresses.
- Clé Redis suffixée par l'indice : les états ne se rattachent pas à une moitié précédente.
- Thruk frontal par backends `http`, avec un essai jetable en premier.
- Indice par l'ordinal du StatefulSet (`auto`), pas un réglage par pod.

## Reste au réalisateur

Nom exact des classes et paquets, format des messages d'erreur, détails du StatefulSet (stratégie de mise à jour), tests,
mise à jour de `CLAUDE.md` et de `docs/`.
