# Workers distants, instance de secours, relecture

Demande (2026-12-08) : « vas y fait ça », à propos de « workers distants, seconde instance, relecture indépendante ».
Conception : `../specs/2026-12-08-guetteur-design.md`, sections 5 à 7 et 9.

## Étapes

- [x] 1. `poller_tag` : zone d'un hôte ou d'un service
- [x] 2. Serveur de workers et programme worker (TLS, un jeton par worker)
- [x] 3. Ordonnanceur : contrôles déportés ; zone sans worker signalée
- [x] 4. Instance de secours (verrou Redis)
- [x] 5. Essai sur la machine : deux workers, coupure, bascule (reprise en 15 s environ après `kill -9`, aucune alerte renvoyée)
- [ ] 6. Relecture indépendante de la branche et corrections

## Décisions

- **Secours et non actif/actif.** Écart avec la section 5 (« les deux traitent les résultats et répondent à
  Thruk »). Les états restent en mémoire d'une seule instance ; l'autre attend un verrou puis les relit dans Redis.
  Coût si faux : réécrire le calcul des états en scripts Redis.
- **TCP avec TLS et une ligne JSON par message**, au lieu de WSS : aucune dépendance de serveur web.
- **La zone d'un worker vient du fichier des jetons**, pas de ce que le worker annonce : un worker compromis ne
  reçoit que les commandes de sa zone.
- **Un contrôle sans réponse n'est pas rejoué ailleurs** : il est refait au cycle suivant.
- **L'alerte d'une zone sans worker** passe par un service témoin déclaré dans la configuration, donc par les
  notifications habituelles.
