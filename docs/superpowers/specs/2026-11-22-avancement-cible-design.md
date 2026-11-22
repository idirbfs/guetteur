# Avancement ciblé du moteur : SLA de démarrage à 100 000 jobs

Date : 2026-11-22. Tickets : #148 (moteur événementiel), #147 (profilage). Décisions prises par Claude sur délégation
explicite du propriétaire (« tu as le feu vert de prendre toute décision jusqu'à arriver à l'objectif »).

## Intention

Objectif du propriétaire : **100 % des démarrages sous le seuil SLA** (`scheduler.metriques.sla-demarrage-ms`, 1 s) à
100 000 jobs (campagne SIMULE CHARGE/CH2/CH3, ~1 500 productions actives, ~12 000 fins de runs par minute).

Mesure du 22/11 10:08 (tout #147 déployé) : 3,4 % des démarrages sous 1 s ; aval p50 3,1 s / p95 15 s ; tête p50 8,3 s /
p95 300 s ; passe rapide 5 s ; base peu chargée (2,6 requêtes actives), moteur à 0,8 cœur.

## Constat

1. **Chaque événement déclenche une passe complète.** Une fin de run publie `AvancementDemande` ; `ReveilMoteur` lance
   `Engine.essayerAvancement`, qui relit toutes les productions ayant du travail (~1 500, ~80 000 runs, 1,1 à 1,8 s de
   lecture) alors qu'une seule production a bougé. Les passes sont en série (verrou `ExclusionMoteur`) : un run prêt
   attend la fin de la passe en cours, puis de la suivante.
2. **Le SLA compte l'attente de la barrière des liens.** La production d'une application dépendante est créée en même
   temps que celle de sa source ; ses runs de tête ont `scheduledAt` = création, mais ne peuvent partir qu'à la fin de la
   production source. Ce délai (minutes) est compté comme retard d'ordonnancement : p95 tête = 300 s.

## Approches considérées

| Approche | Pour | Contre | Retenue |
|---|---|---|---|
| A. **Avancement ciblé en mémoire** sur la réplique porteuse du lease : un événement n'avance que sa production ; passes complètes gardées comme filet, découpées pour ne pas bloquer les événements | supprime la relecture globale par événement, aucune infrastructure nouvelle, garde le lease et le fencing tels quels | une seule réplique travaille (capacité inchangée) | **oui** |
| B. Files Redis Streams consommées par les deux répliques + verrou par production (#148 d'origine) | capacité ×2 | ne raccourcit pas le délai à lui seul (chaque réplique ferait encore des passes complètes) ; nouvelle dépendance critique, livraison au moins une fois, verrous distribués | plus tard, au-dessus de A (même découpage par production) |
| C. Sharding par chaîne entre répliques (#149) | capacité ×2 | même défaut que B, plus les liens et sous-chaînes entre shards | non |

Le délai vient de la relecture globale et de la sérialisation, pas du nombre de répliques : A d'abord. L'interface
d'événements par production prépare B.

## Conception (A)

1. **Événement par production.** `AvancementDemande(runId, productionId)` ; `RunStateService` renseigne la production
   quand il la connaît. `ReveilMoteur` accumule les identifiants de production (ensemble concurrent) pendant la fenêtre de
   regroupement (`scheduler.reveil-regroupement-ms`, 25 ms) puis appelle `Engine.avancerCiblees(ids)`. Un réveil sans
   production (K8S, signal générique) garde l'avancement complet.
2. **`Engine.avancerCiblees`** : même exclusion et même lease que les autres passages ; `RunScheduler.avancerCiblees(ids)`
   ne lit que ces productions (`ProductionRepository.chargerDuesParIds`, mêmes critères que `chargerDues`), puis rejoue
   ses passes sur celles qui ont changé (comme aujourd'hui).
3. **Productions terminées → dépendants.** Quand une production passe à un statut terminal, on cible : la production du
   run parent (sous-chaîne, `parent_run_id`) et les productions retenues par la barrière des liens.
4. **Créneaux ciblés.** `tickCreneaux` crée les productions dues puis n'avance que les productions PENDING échues (au lieu
   d'une passe complète).
5. **Retries différés.** Un run remis en attente avec `next_attempt_at` programme un avancement ciblé de sa production à
   cet instant (minuteur en mémoire ; perdu au redémarrage : la passe complète rattrape).
6. **Passes complètes découpées.** La passe complète (tick rapide et tick complet) traite ses productions par tranches
   (`scheduler.avancement-tranche`, 200) et, entre deux tranches, traite d'abord les productions ciblées en attente : un
   événement n'attend plus la fin d'une passe complète, au plus une tranche. Le tick rapide passe de 2 s à
   `scheduler.tick-fast-ms` inchangé mais n'est plus le chemin normal (filet : poll, places, ressources, orphelins).
7. **SLA : éligibilité après la barrière des liens.** Pour un run de tête dont la chaîne a des liens entrants, l'instant
   d'éligibilité est au plus tôt la fin la plus tardive des productions sources de même date (et non la création de la
   production dépendante).

Invariants conservés : CAS SQL en `REQUIRES_NEW` avant tout lancement, fencing vérifié dans chaque écriture par lot, ordre
des verrous (ids croissants), aucune mise à jour d'état dans une transaction englobante, base seule source de vérité.

## Non-buts

- Deux répliques actives (B) : hors de cette étape.
- Changer la définition du seuil SLA ou exclure des démarrages de la mesure, au-delà de la correction de la barrière.

## Anti-buts

- Un run lancé deux fois, ou une production avancée par deux passages à la fois.
- Perdre un événement sans filet : toute progression doit rester rattrapée par la passe complète.

## Mesure de réussite

Campagne identique (CHARGE/CH2/CH3, ~100 000 jobs), 6 min en régime établi : `scheduler_sla_depasse_total` /
`scheduler_sla_demarrages_total` → objectif 0 (100 %), au minimum p99 < 1 s ; itérer tant que ce n'est pas atteint.
