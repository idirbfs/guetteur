# Jalon 4 : saut d'étape et simulation « et si férié »

## 1. Saut d'étape (opérateur)

- `POST /runs/{id}/skip` (double mapping `/api/v1` + `/api`), droit `PRODUCTION:EXECUTE`, en-tête `X-Operator`.
- Runs acceptés : `WAITING`, `PENDING`, `HELD`. Un run `RUNNING` (ou remis à un agent) ou terminé est refusé en 409 ; un run
  en échec (`DONE_KO` / `ABORTED`) se traite par « forcer OK » (choix : pas de doublon d'action).
- Le run passe `SKIPPED` avec `run.skipped_by_operator = TRUE` (migration V28) et un détail « sauté par l'opérateur <qui> le <date> ».
  Le CAS (`RunRepository.cas`, émission temps réel par l'aspect) et le marquage sont dans la même transaction : le moteur ne voit
  jamais un SKIPPED « de propagation » transitoire. Audit `SKIP_RUN`, puis avancement relancé après commit.
- **Sémantique aval (style VTOM)** : un saut opérateur compte comme une étape terminée avec succès. Les successeurs `ON_SUCCESS`
  et `ALWAYS` continuent, les `ON_FAILURE` ne sont pas joués. Le SKIPPED de propagation reste un échec pour `ON_FAILURE`. Même
  règle pour les portes logiques (elles utilisent les mêmes `satisfactions`).
- Reprise de production et « forcer OK » conservent les sauts opérateur (ils ne repassent pas en `WAITING`) ; la relance complète
  d'une production les efface (`effacerSautsOperateur`) puisque tout repart de zéro.

### Saut prévu pour les prochaines productions
- Table `saut_etape_prevu (chain_step_id, date_production)` unique. `POST /chain-steps/{id}/planned-skips {dateProduction}`
  (idempotent), `GET` (liste) et `DELETE /chain-steps/{id}/planned-skips/{date}`. Refusé en 409 si la production de cette date existe
  déjà (il faut alors sauter son run) ou si l'étape est retirée. Audit `PLAN_SKIP_STEP` / `CANCEL_SKIP_STEP` sur la cible `chain <id>`.
- À la création de la production (`TriggerScheduler.creerProduction`, chaîne déjà verrouillée), le saut est consommé par un
  `DELETE` ciblé et le run naît `SKIPPED` + `skipped_by_operator`. Non géré : les productions créées par `SousChaineLanceur`.
- Pas de bump de `chain.version` : ce n'est pas un changement de conception.

## 2. Simulation « et si » du planning

- `GET /planning/simulation?jours=14&ferie=2026-12-24&ferie=...&ouvert=...&calendrier=<id>...` (droit `PLANNING:READ`, mêmes filtres que
  `GET /planning`). Réponse : `{planning: [ChainPlan], differences: [{chainId, chainName, applicationCode, date, type, plannedAvant,
  plannedApres, productionDateAvant, productionDateApres}]}`.
- Lecture seule : seul `PlanningService` surcharge la lecture d'ouverture d'un calendrier (`Hypothese`), rien n'est écrit. Les jours
  s'appliquent à tous les calendriers des déclencheurs, ou seulement à ceux listés par `calendrier`. Un jour à la fois férié et ouvert est férié.
- Différences : `SUPPRIMEE` (tirage prévu devenu fermé), `AJOUTEE` (fermé devenu ouvert), `DECALEE` (même tirage mais date de production
  recalée : offset puis dernier jour ouvert, comme `ProductionDateResolver`).
- Limite assumée : la politique de rattrapage (`CatchUpPolicy`) ne s'applique qu'aux créneaux manqués par le tick ; un créneau tombé un
  jour fermé est ignoré, jamais reporté. La simulation reflète donc ce comportement (suppression + recalage de la date de production),
  elle ne simule pas de rattrapage après arrêt. Horizon plafonné à 31 jours comme le planning.

## 3. Front
- Exploitation : bouton « Sauter » (confirmation inline) sur un run WAITING/PENDING/HELD ; motif « Sautée par l'opérateur » visible ensuite.
- Planning : bouton « Simulation « et si » », saisie de jours fériés / ouverts, différentiel listé et cellules cerclées.
  Le « saut prévu » n'a pas d'écran (API seule).
