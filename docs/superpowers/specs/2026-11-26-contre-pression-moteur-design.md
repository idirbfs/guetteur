# Contre-pression globale du moteur Redis (#259)

## Problème

La limite de productions simultanées (#256) borne chaque application, pas le moteur. 9 000 applications à limite 3
demandent plus que la capacité mesurée (~150 000 fins de runs/min) : le retard de démarrage monte, les productions
s'accumulent, et tout s'emballe (essai du 2026-11-26 : 162 000 productions actives, 530 000 runs `RUNNING`, Redis plein).
Il faut un frein global : quand le moteur est en retard, ne plus créer de travail facultatif jusqu'au retour à la normale.

## Ce qui est freiné

Uniquement les **créneaux `CYCLIC`** (nouvelle occurrence comme première occurrence d'une date). Un cyclique est par
nature répétable : un créneau ignoré est rattrapé par le suivant. CRON, MANUAL, WEBHOOK, `Engine.fire`, filles de
`SUB_CHAIN` et productions créées par un lien depuis une source déjà créée ne sont **jamais** freinés (travail attendu
une fois, souvent métier). Une production liée en aval d'un cyclique ignoré n'est pas créée non plus (sa source ne l'est
pas), comme aujourd'hui pour un cycle sauté.

Créneau ignoré = même traitement qu'un cycle sauté par la limite : créneau passé compté dans
`scheduler_cycles_sautes_total{environnement,chaine,motif="contre_pression"}` et perdu (marque posée) ; créneau
anticipé (à venir) non créé et réévalué à son heure (`creneauxBloques`), donc compté seulement s'il est encore freiné à
l'heure. Le compteur existant gagne l'étiquette `motif` : `limite` (cycle précédent actif / limite de l'application)
ou `contre_pression`.

## Signal

Trois mesures, la contre-pression s'**active** dès que l'une dépasse son seuil d'entrée :

1. **Retard de démarrage observé** (signal principal, toujours actif) : moyenne des `retardMs` (attente entre la mise
   en file et le démarrage, calculée par `demarrer.lua` à partir de `pretLe`) des runs démarrés par cette réplique sur
   la fenêtre courante et la précédente (`fenetre-ms`). Coût de mesure **nul** : la valeur revient déjà au moteur avec
   chaque démarrage (`ResultatDemarrage.retardMs`), elle est seulement additionnée en mémoire (`ObservateurRetardDemarrage`).
   `pretLe` est reposé à la remise en file d'un retry : le délai de retry n'est pas compté comme du retard.
   Les runs `K8S_JOB` sont exclus (ils attendent volontairement le quota `scheduler.k8s.max-concurrent`) ; les runs
   `AGENT` ne passent pas par ce chemin (remise par agent). Fenêtre sans démarrage = retard 0.
2. **Plafond de runs actifs** (facultatif, 0 = ignoré) : runs `RUNNING` (taille des index par instance,
   `enCoursTotal`, O(instances)) + runs prêts en file (`enFile`, un `ZCARD` par type), sommés sur tous les shards.
3. **Plafond de productions actives** (facultatif, 0 = ignoré) : `ZCARD app0000:actives` par shard, O(1).

Les plafonds ne sont lus dans Redis que s'ils sont configurés, au plus une fois par `fenetre-ms`, par la seule réplique
qui crée les productions : quelques dizaines de commandes O(1) toutes les 10 s.

Pourquoi pas les signaux suggérés au départ :

- **Retard de la file `app0000:aEvaluer`** : une fin de run y réinscrit la production avec le score 0 (`terminer.lua`),
  le plus petit score n'a donc pas de sens temporel ; seul le nombre d'entrées dues est mesurable, sans unité de temps.
- **Âge du plus ancien run prêt** : le score de file mêle la priorité (`(1000 - priorité) × 10¹² + ms`), la tête de file
  n'est pas la plus ancienne ; un retry revient à son score d'origine et ferait croire à des minutes de retard.

Limite connue : un moteur **totalement bloqué** (aucun démarrage) a un retard observé de 0. Les plafonds couvrent ce cas
(la file et les productions actives montent) : il est recommandé d'en régler au moins un en production.

## Hystérésis

- Entrée : `retard ≥ retard-entree-ms` (60 s) **ou** `runs actifs ≥ plafond-runs-actifs` **ou**
  `productions actives ≥ plafond-productions-actives`.
- Sortie : seulement après `duree-minimale-ms` (60 s) d'activation, et quand **toutes** les mesures sont repassées sous
  leur seuil de sortie : `retard < retard-sortie-ms` (15 s), plafonds `< plafond × sortie-pourcent / 100` (80 %).
- L'état est réévalué au début de chaque passage de création (`TriggerScheduler.computeProductions` : tick complet et
  réveil à l'heure des créneaux) ; une mesure Redis en échec ne change pas l'état.
- Désactiver la fonction à chaud remet l'état à inactif.

## Répliques et shards

- Décision **locale à la réplique qui détient le lease** (elle seule crée les productions) ; pas d'état partagé dans
  Redis. Au changement de porteur, le nouveau part inactif et décide sur sa première mesure.
- Le retard observé est celui des démarrages de cette réplique ; les files sont communes à toutes les répliques, le
  retard d'une réplique représente donc celui du moteur.
- Plafonds : comptes sommés sur tous les shards par la façade `MagasinShards` (borne globale).
- Jauges sur chaque réplique : `scheduler_contre_pression_active` (0/1, vaut 1 seulement sur le porteur du lease quand
  elle est active : lire le `max`) et `scheduler_contre_pression_retard_demarrage_ms` (dernière mesure).

## Réglages (`scheduler.moteur.contre-pression.*`, section 28)

| clé | défaut | rôle |
|---|---|---|
| `enabled` | `false` | désactivée : rien ne change tant que l'administrateur n'a pas décidé |
| `retard-entree-ms` | 60000 | seuil d'activation du retard moyen de démarrage |
| `retard-sortie-ms` | 15000 | retour à la normale du retard |
| `plafond-runs-actifs` | 0 | runs `RUNNING` + prêts en file, 0 = ignoré |
| `plafond-productions-actives` | 0 | productions actives, 0 = ignoré |
| `sortie-pourcent` | 80 | sortie des plafonds sous ce pourcentage |
| `duree-minimale-ms` | 60000 | durée minimale d'activation (anti-battement) |
| `fenetre-ms` | 10000 | fenêtre du retard moyen et période minimale des mesures Redis |

Mode `postgres` : sans effet (aucun bean de mesure).

## Choix faits seuls, et leur coût s'ils sont faux

1. **Moyenne plutôt que maximum ou percentile** : robuste aux valeurs isolées (run remis en file après un `WAIT` non
   acquitté, ressource libérée tard). Coût si faux : une queue de distribution longue (quelques runs très en retard,
   la majorité à l'heure) ne déclenche pas ; à corriger par un percentile sur la même fenêtre.
2. **K8S_JOB exclu du retard** : sinon un quota K8S saturé gèlerait tous les cycliques, y compris ceux qui n'ont aucun
   job K8S. Coût si faux : une saturation propre aux K8S_JOB n'est pas freinée (le quota la borne déjà).
3. **Les runs qui attendent une place d'exécuteur (threads SHELL, HTTP…) comptent** : c'est une saturation de capacité
   de la réplique. Coût si faux : un petit `worker-threads` déclenche la contre-pression pour tout le monde.
4. **Décision locale au porteur du lease**, sans état Redis : simple et sans coût. Coût si faux : le retard d'une seule
   réplique est vu (acceptable, files communes) et l'état repart à zéro au changement de porteur.
5. **Frein global, pas par application** : toutes les applications cycliques sont freinées, même les petites.
   Coût si faux : une application critique cyclique perd des créneaux ; la contourner exige aujourd'hui un CRON.
6. **Créneau freiné perdu** (pas reporté) : cohérent avec un cycle sauté. Coût si faux : aucune rattrapage après
   l'épisode, il faudrait une politique de reprise dédiée.
7. **Seuils par défaut** (60 s / 15 s / 60 s) choisis sans mesure sur le cluster : à valider pendant la campagne de charge.
