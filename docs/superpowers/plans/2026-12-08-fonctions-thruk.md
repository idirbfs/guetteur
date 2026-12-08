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
- [ ] 8. Côté Thruk : graphes, Config Tool, rapports

## Décisions prises en route

- La mémoire du processus fait foi. PostgreSQL garde l'historique, les commentaires, les downtimes, les acquittements
  et les notifications à envoyer ; Redis garde une copie des états. L'écart avec les scripts Redis de la conception
  (sections 5 et 7) attend les workers distants. Coût si faux : à réécrire pour deux instances.
- Sans base configurée : H2 en mémoire, même code SQL. Tout est perdu à l'arrêt.
- PostgreSQL et Redis installés sur WSL, liés à la boucle locale ; accès dans `~/.config/guetteur/env`.
