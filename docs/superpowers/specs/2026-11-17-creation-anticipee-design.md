# Création anticipée des productions : conception

Date : 2026-11-17. Branche `feat/creation-anticipee`.

## Problème

Charge mesurée en production : 800 chaînes CYCLIC à 30 s. Au créneau T, `ReveilCreneaux` réveille le moteur, `TriggerScheduler.computeProductions` crée les 800 productions en 2,3 s, puis l'avancement passe les têtes `WAITING -> PENDING -> RUNNING`. Retard de démarrage SLA des têtes : environ 3,4 s ; objectif p95 < 0,5 s.

## Décision

Créer les productions en avance (`scheduler.creneaux.anticipation-ms`, défaut 10 000, 0 = comportement historique) et ne démarrer les runs qu'à l'instant du créneau.

## Conception

1. **Créneaux évalués** : `processTrigger` calcule les créneaux de `]last_fired_at ; maintenant + anticipation]`. Les passés suivent la politique de rattrapage (inchangée) ; les futurs sont créés sans rattrapage. `last_fired_at` est posé à l'horizon (`maintenant + anticipation`) : un créneau anticipé n'est ni recréé ni sauté au tick suivant ni au réveil de T. Si la liste atteint `max-slots-per-tick`, la marque reste `maintenant` (comme avant) et aucun créneau futur n'est créé.
2. **Marqueur** : migration V34, `production.scheduled_at` (nul sauf production anticipée). Pas de nouveau statut : `PENDING` avec `scheduled_at` futur. Un marqueur explicite plutôt que `run.scheduled_at` seul, car les tests et le rattrapage posent des `scheduledAt` futurs sans être des anticipations ; il évite aussi toute jointure sur `run` dans les requêtes chaudes.
3. **Garde de démarrage** : l'unique chemin d'avancement (`RunScheduler.avancer`) lit `chargerDues(maintenant)` ; une production anticipée n'est pas lue, donc aucun run (tête, aval, porte, sous-chaîne, lot ou unitaire) ne quitte `WAITING`. `hasActiveProductions` et `statutsParProduction` appliquent le même critère : pas de tick rapide ni de lecture inutile pendant l'attente. `Engine.fire` (`scheduled_at` nul, `scheduledAt` du run = maintenant) est inchangé.
4. **Réveil** : `ReveilCreneaux` programme, pour le prochain créneau T, un réveil de création à `T - anticipation` (`Engine.tickCreneaux`) puis un réveil d'avancement à T (`Engine.essayerAvancement`, sans recalcul des déclencheurs). Il sait que la création est faite par la mémoire du créneau tenté et par `TriggerScheduler.couvertJusqua` (horizon du dernier passage, ignoré s'il dépasse maintenant + anticipation). Un créneau resté bloqué (point suivant) fait refaire le passage complet à T.
5. **Cycle précédent actif** : le créneau à venir d'un CYCLIC n'est pas créé si une production de la chaîne est active ; `last_fired_at` s'arrête à `T - 1 ms` (le créneau reste dû) et la décision se reprend à T, comme avant. Cela évite de perdre un cycle quand le précédent finit entre `T - 10 s` et T. Pas de métrique `cycles_sautes` pour un créneau à venir.
6. **Changement de conception** : `ProductionsAnticipees.annulerPourChaine`, appelé par un aspect sur `ChainRepository.bumpVersion` / `compareAndBump` (règle existante : tout écran qui modifie un élément d'une chaîne la bumpe) et par la suppression d'une chaîne. Les productions anticipées de la chaîne et de ses aval créés par lien (sans déclencheur propre, même date et occurrence) sont SUPPRIMÉES (runs non démarrés, puis production), pas passées en `ABORTED` : une production `ABORTED` resterait l'« existante » de la date et empêcherait la recréation (CRON : une par date) ou ferait avancer l'occurrence (CYCLIC). `last_fired_at` des déclencheurs est ramené à maintenant (`reculerMarque`, même si rien n'est supprimé : un créneau écarté doit être réévalué). Les sauts d'étape prévus consommés par une production supprimée sont rendus. Ordre de verrous : chaîne d'abord (`lockById`), puis chaînes aval dans l'ordre du graphe. Audit `CANCEL_ANTICIPATED_PRODUCTIONS` (cible `chain <id>`, sans valeur de secret). Si un run a quitté `WAITING` pendant l'opération (créneau atteint), `ConflictException` : la transaction appelante est annulée.
7. **Publication** : `ChainDesignService.premiereEnCours` ignore les productions anticipées ; l'annulation a lieu dès le verrou de version. Une production déjà démarrée bloque toujours (409).
8. **Observabilité** : `scheduler_productions_anticipees_total`, `scheduler_productions_anticipees_annulees_total`. Le retard SLA reste mesuré depuis `scheduledAt`.

## Cas limites

Traités : créneau hors calendrier ou hors fenêtre (même décision qu'à l'heure, marque avancée) ; CRON et CYCLIC ; catch-up passé inchangé ; réveil manqué (filet du tick complet, avec la création dès que la fenêtre est ouverte) ; réplique sans lease (pas de reboucle) ; redémarrage (la marque est en base) ; désactivation, modification, suppression du déclencheur ; publication ; anticipation à 0.

Non traités : un lancement manuel d'une chaîne qui a déjà une production anticipée de la même date renvoie cette production (départ à son heure, au plus 10 s plus tard) ; si on baisse l'anticipation, les productions déjà créées partent à leur heure ; les jauges de parallélisme comptent les runs `WAITING` anticipés ; la liste `/productions` expose `scheduledAt` mais l'UI ne distingue pas encore visuellement les anticipées ; une production anticipée d'une chaîne liée (aval avec déclencheur propre) n'est pas annulée par la publication de la chaîne amont.
