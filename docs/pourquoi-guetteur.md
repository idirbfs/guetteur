# Pourquoi Guetteur

Guetteur est le moteur de supervision qui remplace notre Shinken. Il exécute les contrôles (NRPE, ping, SNMP, scripts maison),
calcule les états, envoie les alertes et s'affiche dans Thruk, que nous gardons tel quel. Ce document explique pourquoi nous
en avons besoin et ce que nous gagnons. Les chiffres viennent des mesures du dépôt (`docs/mesure-*.md`) ; les limites sont
dites à la fin.

## Le problème

Notre supervision repose sur un Shinken communautaire très ancien, qui n'est plus guère maintenu. Une supervision est le filet
de sécurité de tout le reste : quand elle tombe en panne ou se trompe, personne ne le voit avant que les utilisateurs
ne le disent. Aujourd'hui :

- plus personne n'en publie de correctif, et nous ne maîtrisons pas son code ;
- il ne peut pas évoluer avec nos besoins : monter en charge, répartir le travail entre plusieurs machines, tenir une panne ;
- chaque incident sur lui coûte du temps à des gens qui connaissent mal son fonctionnement interne.

## Ce que Guetteur change

**Nous le maîtrisons.** Java 25 et Spring Boot, comme nos autres applications (APP0000), avec les mêmes outils de déploiement :
Gitea, Argo CD, Kubernetes. Un développeur de l'équipe peut le lire, le corriger et le faire évoluer. Il est testé de façon
automatique (268 tests) et le code est versionné.

**Rien à réapprendre, rien à jeter.**
- Thruk 3.34 s'y connecte par Livestatus sans modification : vue tactique, hôtes, services, journal, commentaires, downtimes,
  rapports, Config Tool. Les droits par utilisateur sont respectés.
- Les fichiers `.cfg` de Shinken restent la source de vérité, dans Git, avec héritage par `use`, groupes, périodes,
  escalades, dépendances, flapping, acquittements, downtimes et contrôles passifs.
- Les plugins existants ne changent pas.
- Une directive inconnue fait refuser le démarrage en la nommant : plus de réglage ignoré en silence.

**Il est fait pour grossir.** La charge actuelle est de 20 000 contrôles par minute, la cible de 100 000.

| Essai | Résultat |
|---|---|
| 22 000 contrôles par minute (charge actuelle) | retard p99 de 1 ms, 0 créneau sauté |
| 200 200 par minute, deux Guetteur | 0 créneau sauté, 0 contrôle sans réponse, p99 de 1 à 25 ms |
| 400 400 par minute, un Guetteur par machine | tenus : 0 créneau sauté, 0 sans réponse, p99 de 4 à 81 ms |

Quatre fois la cible, avec deux instances et 12,6 cœurs au total. Le coût par contrôle reste le même quand on ajoute un
réplica : on ajoute des machines, pas de la complexité.

**Il répartit lui-même le travail.** Deux Guetteur ou plus se partagent les hôtes. Le mode dynamique (construit et testé, pas
encore activé en production) répartit les hôtes selon la charge réelle de chaque heure de la semaine : on n'étiquette plus
rien à la main. Si un réplica tombe, les autres reprennent ses hôtes ; si un réplica arrive, il prend sa part. Tout cela
**à chaud, sans redémarrer** : le déplacement d'un hôte dure en général moins d'une seconde, et un changement de configuration
depuis Thruk s'applique de la même manière. Un hôte n'est jamais contrôlé par deux réplicas à la fois.

**Il ne perd pas d'alerte.** Une transition d'état et sa demande de notification s'écrivent ensemble, de façon atomique ; la
notification est livrée au moins une fois. Une zone sans worker vivant déclenche une alerte et marque ses services comme
périmés, jamais comme « OK ». Une surveillance de Guetteur lui-même (métriques, chien de garde externe) est prévue par la
conception mais **n'est pas encore construite** : voir `docs/exploitation/limites-et-manques.md`.

**Il est plus sûr.**
- Pas de shell : chaque contrôle est un processus lancé avec ses arguments, donc une valeur de macro ne peut pas injecter
  de commande.
- Les communautés SNMP et les mots de passe ne figurent ni dans les journaux ni dans ce que Livestatus expose.
- Les workers des zones isolées se connectent eux-mêmes au serveur, en TLS, avec un jeton chacun ; ils n'ont jamais accès à Redis.
- NRPE est exécuté par un client interne : 501 appels par seconde contre 416 avec le binaire `check_nrpe`, et près de trois fois
  moins de CPU par appel (4,3 ms contre 11,8 ms).

## Une migration sans risque

1. Guetteur tourne à côté de Shinken, notifications coupées, sur un petit groupe d'hôtes.
2. On compare les états des deux.
3. On bascule par zone ou par groupe d'hôtes.

Le retour arrière consiste à réactiver les notifications de Shinken. Pendant la période parallèle, les machines reçoivent
chaque contrôle deux fois.

Guetteur est déjà déployé sur le cluster du homelab par Argo CD (PostgreSQL, Redis, Guetteur et Thruk dans l'espace de noms
`guetteur`), avec la même chaîne d'intégration que APP0000.

## Ce qu'il faut savoir

Une présentation honnête vaut mieux qu'une surprise :

- **Les mesures sont faites sur nos machines de développement**, avec des cibles locales qui répondent aussitôt : pas de
  latence réseau, pas de délai dépassé, et des plugins surtout en C. Des scripts Perl ou Python coûteraient plus de CPU.
  Un essai avec nos vrais plugins et nos vrais réseaux reste à faire avant la bascule.
- **Les règles métier de Shinken (`bp_rule`) ne sont pas reprises.** Le chargeur les refuse et les nomme : elles doivent être
  réécrites autrement.
- **Pas d'interface propre** : Thruk reste l'interface. Chaque montée de version de Thruk doit rejouer le parcours de
  vérification Livestatus.
- **NRPE avec les vieux agents** utilise un chiffrement sans authentification (ADH), comme `check_nrpe` : Guetteur n'ajoute
  pas de faiblesse, mais n'en retire pas.
- **Livestatus n'a ni authentification ni chiffrement** : son port reste lié à `127.0.0.1`.
- **Une panne de Redis de plus de 10 secondes arrête les contrôles en mode dynamique** (réglage `isolement`, qui évite
  qu'un hôte soit contrôlé en double). On peut le désactiver, au risque de ce double contrôle.
- **Le mode dynamique n'a pas encore tourné en production.** Il est testé (suite de tests, essais à plusieurs processus avec
  un vrai Redis), mais pas sous la charge réelle.

## Ce que nous demandons

1. Valider l'approche : Guetteur remplace Shinken, Thruk reste.
2. Choisir un premier groupe d'hôtes pour la période parallèle.
3. Fournir les informations qui manquent pour dimensionner : les fonctions de Shinken réellement utilisées, le mélange réel
   de plugins et leur durée moyenne, et les zones réseau.

Pour le fonctionnement détaillé : `docs/superpowers/specs/2026-12-08-guetteur-design.md` (conception),
`docs/partage-de-charge.md` (répartition) et `docs/mesure-200000-k8s.md` (mesures sur le cluster).
