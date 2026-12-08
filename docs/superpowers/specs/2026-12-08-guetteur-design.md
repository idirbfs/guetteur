# Guetteur : moteur de supervision (conception)

Date : 2026-12-08. Statut : à approuver.

Les mentions **(hypothèse)** signalent une information non vérifiée. Les mentions **(choix)** signalent une décision proposée par le rédacteur, à corriger si besoin.

## 1. Intention

L'entreprise exploite un Shinken communautaire très ancien, qui n'est plus guère maintenu. Guetteur le remplace par un produit que l'équipe maîtrise et maintient. Il exécute des contrôles cycliques (NRPE, ping, SNMP, scripts maison), en déduit des états, alerte, et affiche le tout dans Thruk.

Volume : 20 000 contrôles par minute aujourd'hui (333 résultats/s), cible de 100 000 par minute (1 667 résultats/s). La cible « par minute » est une lecture de la demande **(hypothèse)**.

## 2. Objectifs et limites

**Objectifs**
- Tenir 2 000 résultats/s en essai de charge, soit la cible avec une marge.
- Lancer 99 % des contrôles moins de 5 s après l'heure prévue **(choix)**.
- Ne perdre aucune alerte. Un contrôle perdu est acceptable : il est refait au cycle suivant.
- Fonctionner avec Thruk 3.34 sans modifier Thruk.

**Hors périmètre**
- Une interface web propre : Thruk est l'interface.
- La découverte automatique des machines.
- La réécriture des plugins existants.
- La compatibilité avec les pollers Shinken.

**Ce qui serait un échec**
- Un hôte affiché OK alors que plus rien ne le contrôle.
- Guetteur arrêté sans que personne ne soit prévenu.
- Une directive de configuration ignorée en silence.

## 3. Approches étudiées

| Approche | Pour | Contre |
|---|---|---|
| **A. Guetteur fait tout** et répond à Thruk en Livestatus | chaîne maîtrisée, montée en charge | le plus de code, Livestatus surtout |
| B. Guetteur ordonnance, Naemon tient les états | moins de code | configuration en double, Naemon goulot à la cible |
| C. Naemon et Mod-Gearman | presque rien à écrire | tenue à la cible non mesurée, produit non maîtrisé |

**Retenue : A**, par décision du porteur du projet.

## 4. Architecture

```
fichiers .cfg ──> Guetteur serveur <──Livestatus── Thruk
                   |        |
                 Redis   PostgreSQL
                   |
                Guetteur serveur <──WSS── worker (par zone) ──> plugins ──> machines
```

Java 25 et Spring Boot, comme APP0000.

| Composant | Rôle |
|---|---|
| Chargeur de configuration | lit les fichiers `.cfg` |
| Ordonnanceur | met à disposition les contrôles dus |
| Worker | exécute les plugins et rend les résultats |
| Traitement des résultats | calcule les états, produit les alertes |
| Notificateur | envoie les alertes |
| Serveur Livestatus | répond à Thruk |

## 5. Ordonnancement

- Un ensemble trié Redis porte l'heure du prochain lancement de chaque contrôle.
- Le premier lancement est décalé de `empreinte(contrôle) modulo intervalle` pour étaler la charge.
- Un script atomique retire les contrôles dus, les place dans la file de leur zone et pose une échéance.
- Un contrôle en vol n'est jamais relancé.
- L'heure suivante vaut l'heure prévue plus l'intervalle, sans dérive. Avec plus d'un intervalle de retard, les créneaux manqués sont sautés et comptés.
- Une échéance dépassée sans résultat remet le contrôle en file avec un numéro de tentative supérieur.
- Les clés sont réparties par hôte dès le départ, avec **un seul Redis** au début **(choix)** : 1 667 résultats/s ne justifient pas plusieurs instances. Un hôte et ses services restent ensemble.
- Deux instances du serveur. Une seule ordonnance, grâce à un verrou à expiration. Les deux traitent les résultats et répondent à Thruk.

## 6. Workers

Le worker ouvre lui-même la connexion vers le serveur et n'accède jamais à Redis **(choix)** : Redis reste ainsi invisible des zones isolées.

Échanges :
1. Le worker annonce sa zone et le nombre de places libres.
2. Le serveur envoie un lot : identifiant, tentative, arguments de la commande, délai.
3. Le worker renvoie par lot : identifiant, tentative, code, sortie, durée.

Règles d'exécution :
- un processus par contrôle, sans shell ;
- seuls les répertoires de plugins déclarés **sur le worker** sont exécutables ;
- au-delà du délai, tout l'arbre de processus est tué et l'état est CRITICAL, valeur réglable ;
- un code hors de 0 à 3 vaut UNKNOWN ;
- la sortie est tronquée à une taille maximale ;
- au moins deux workers par zone.

La ligne de commande Nagios est découpée en arguments **au chargement**, puis les macros (`$HOSTADDRESS$`, `$ARG1$`, `$USERn$`) sont remplacées argument par argument. Une valeur ne peut donc pas injecter de commande. Les commandes qui utilisent un tube, une redirection ou un enchaînement sont refusées et listées au chargement : elles doivent devenir des scripts.

Un client NRPE natif en Java n'est envisagé que si la mesure montre que le lancement de `check_nrpe` limite le débit. Les vieux agents NRPE utilisant ADH, un chiffrement sans authentification, s'y prêtent mal.

## 7. États et alertes

Un résultat est traité par un script Redis atomique qui :
1. ignore une tentative périmée ;
2. met à jour l'état courant (SOFT ou HARD, selon `max_check_attempts` et `retry_interval`) ;
3. planifie le contrôle suivant ;
4. écrit, **dans le même script**, l'événement de changement d'état et la demande de notification.

Le notificateur acquitte une demande après l'envoi : la livraison est donc « au moins une fois ». Si Redis perd la dernière seconde d'écritures, l'état et la notification disparaissent ensemble, et le résultat suivant refait la transition.

Dans le périmètre :
- états SOFT et HARD, silence des services d'un hôte DOWN, parents et état UNREACHABLE ;
- périodes horaires, acquittements, downtimes, commentaires ;
- notifications par courriel et webhook **(hypothèse sur les canaux)** ;
- **flapping** : calcul Nagios sur les 21 derniers états, avec seuils bas et haut ; les notifications sont suspendues pendant l'oscillation ;
- **escalades** : `hostescalation` et `serviceescalation`, par rang de notification ;
- **dépendances** : `hostdependency` et `servicedependency`, qui suspendent le contrôle ou la notification selon les critères configurés ;
- **résultats passifs** : reçus par la commande Livestatus `PROCESS_SERVICE_CHECK_RESULT` et son équivalent pour les hôtes, avec contrôle de fraîcheur (`check_freshness`). Tout autre canal de réception utilisé aujourd'hui (NSCA par exemple) reste **à préciser**.

Hors périmètre, par décision : les **règles métier** de Shinken (`bp_rule`). Le chargeur les refuse et les nomme.

Les dépendances peuvent relier des hôtes différents. Leur évaluation lit le modèle en mémoire (section 9), pas le seul Redis de l'hôte contrôlé.

Une zone sans worker vivant déclenche une alerte, et ses services sont marqués périmés (`staleness`), jamais laissés OK sans réserve.

## 8. Données

| Donnée | Stockage |
|---|---|
| État courant, files, échéances | Redis (AOF) |
| Changements d'état, notifications envoyées | PostgreSQL |
| Acquittements, downtimes, commentaires | PostgreSQL, recopiés dans Redis |
| Mesures (`perfdata`) | base de séries temporelles, **à préciser** |

Aucun résultat sans changement d'état n'est écrit dans PostgreSQL.

## 9. Thruk et Livestatus

- Chaque instance garde en mémoire la configuration et les états, tenus à jour par le flux d'événements. Les requêtes de Thruk ne parcourent pas Redis.
- La table `log` est servie depuis PostgreSQL.
- Les commandes `COMMAND` de Thruk (acquittement, downtime, nouveau contrôle) sont prises en charge.
- **Méthode :** relever les requêtes réellement envoyées par Thruk 3.34 à un Naemon de référence, puis en faire le jeu de tests. On n'implémente que les tables, colonnes et en-têtes observés.

**Sécurité :** Livestatus n'a ni authentification ni chiffrement, et il accepte des commandes. Le port n'est ouvert qu'au serveur Thruk, avec un tunnel TLS entre les deux s'ils ne sont pas sur le même hôte.

La liaison avec les workers est chiffrée, avec un jeton par worker. Les communautés SNMP et les mots de passe ne figurent jamais dans les journaux, ni dans ce que Livestatus expose.

## 10. Configuration

Les fichiers `.cfg` de Shinken restent la source de vérité **(choix)**, versionnés dans Git. Guetteur gère les objets courants, l'héritage par `use` et les groupes. Il refuse de démarrer sur une directive qu'il ne connaît pas et la nomme. Un rechargement est appliqué en bloc et conserve les états, retrouvés par nom d'hôte et de service.

## 11. Surveillance de Guetteur

- Métriques : retard de lancement, résultats par seconde, workers vivants, contrôles en retard, notifications en attente.
- Un **chien de garde externe** reçoit un signal régulier et alerte quand il cesse.

## 12. Bascule

1. Guetteur tourne à côté de Shinken, notifications coupées, sur un petit groupe d'hôtes.
2. Les états des deux sont comparés.
3. La bascule se fait par zone ou par groupe d'hôtes. Le retour arrière consiste à réactiver les notifications de Shinken.

Pendant la période parallèle, les machines reçoivent **deux fois** les contrôles.

## 13. Preuves à apporter, dans l'ordre

1. Thruk 3.34 affiche un hôte et un service servis par Guetteur. Un échec remet en cause l'approche A.
2. Un worker est mesuré avec le mélange réel de plugins : cela fixe leur nombre (6 à 8 à la cible, **hypothèse** de 300 contrôles/s par machine).
3. La chaîne complète tient 2 000 résultats/s avec un plugin simulé.

## 14. Code repris d'APP0000

Le dépôt est un clone d'APP0000 (`8f09f62`). Le modèle chaîne, production et run ne convient pas à la supervision.

- **Repris comme modèle :** accès Redis (Lettuce, scripts Lua), files et prise par lot, échéances, répartition, sécurité OIDC, métriques.
- **Retiré :** chaînes, productions, DAG, exécuteurs, éditeur de conception, et leurs migrations Flyway. Guetteur repart d'une base vide.
- **Avant tout envoi vers Gitea :** adapter `.gitea/workflows/` et `k8s/`, qui visent encore APP0000. Réécrire `CLAUDE.md`.

## 15. Informations à obtenir

| Information | Ce qu'elle change |
|---|---|
| Fonctions Shinken réellement utilisées | contenu de la première version |
| Destination actuelle des mesures et des graphes | stockage des `perfdata` |
| Types de contrôles et proportions | dimensionnement des workers |
| Durée moyenne `execution_time` | contrôles en vol |
| Version des agents NRPE | client natif possible ou non |
| Zones réseau | nombre et placement des workers |

## 16. Laissé à la réalisation

Noms des paquets et des clés Redis, format exact des messages des workers, taille des lots, schéma PostgreSQL.
