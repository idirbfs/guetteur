# Toutes les fonctions de Thruk

Demande (2026-12-08) : « tu fais tout ça ». Exécution en autonomie, un commit par étape.
Conception : `../specs/2026-12-08-guetteur-design.md`.

## Étapes

- [x] 1. Commandes `COMMAND`, commentaires, acquittements, downtimes (vérifié depuis Thruk)
- [x] 2. Journal des événements (table `log`) (historique, disponibilité, tendances vus dans Thruk)
- [x] 3. `hostgroup`, `servicegroup`, `contact`, `contactgroup`, `timeperiod` (pages de groupes vues dans Thruk)
- [x] 4. Droits par utilisateur (`AuthUser`) (vérifié avec trois utilisateurs Thruk)
- [x] 5. Notifications et escalades (envoi par la commande du contact, page des notifications vue)
- [x] 6. Flapping, dépendances, parents, résultats passifs et fraîcheur
- [x] 7. États conservés au redémarrage (Redis) (redémarrage vérifié : états retrouvés, aucune ancienne alerte renvoyée)
- [x] 8. Côté Thruk : graphes, Config Tool, rapports (graphe Grafana vu, alias modifié depuis Thruk puis
  rechargé, un rapport SLA en PDF)

## Décisions prises en route

- La mémoire du processus fait foi. PostgreSQL garde l'historique, les commentaires, les downtimes, les acquittements
  et les notifications à envoyer ; Redis garde une copie des états. L'écart avec les scripts Redis de la conception
  (sections 5 et 7) attend les workers distants. Coût si faux : à réécrire pour deux instances.
- Sans base configurée : H2 en mémoire, même code SQL. Tout est perdu à l'arrêt.
- PostgreSQL et Redis installés sur WSL, liés à la boucle locale ; accès dans `~/.config/guetteur/env`.
- Mesures au protocole de lignes InfluxDB, affichées par Grafana. La destination réelle des graphes de l'entreprise
  reste inconnue. Coût si faux : un autre exportateur dans `mesures/`.
- Rechargement = vérification puis redémarrage (code 75), états relus dans Redis. Pas de rechargement à chaud.

## Reste ouvert

- La colonne `check_command` expose les arguments des commandes : une communauté SNMP passée en `$ARGn$` serait
  visible dans Thruk, contrairement à la section 9 de la conception.
- Guetteur n'autorise pas les `COMMAND` par utilisateur : il se fie à Thruk.
- Aucune relecture indépendante de la branche.
- Oscillation, dépendances, escalades et fraîcheur : couvertes par les tests, pas observées sur la pile en marche.
- Pas de workers distants, ni de seconde instance.
