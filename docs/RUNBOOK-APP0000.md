# Runbook valeur — APP0000 Ordonnanceur

## Dashboard Grafana
- URL : Grafana → dashboard **"APP0000 — Ordonnanceur"** (uid `ordonnanceur-app0000`)
  ou `/d/ordonnanceur-app0000`.
- Provisionné par le ConfigMap `monitoring/app0000-ordonnanceur-dashboard`
  (label `grafana_dashboard=1`, sidecar `grafana-sc-dashboard`).
- Panneaux : âge du dernier tick (jauge, seuils 45/95 s), runs 24 h,
  productions KO 24 h, runs abortés opérateur 7 j, séries KO/dispatch.

## Métriques exposées (`/actuator/prometheus`)
| Métrique | Sens |
|---|---|
| `scheduler_last_tick_seconds_ago` | âge du dernier tick moteur ; > 35 s pendant 2 ticks = incident |
| `scheduler_runs_dispatched_total` | runs démarrés (cumul) |
| `scheduler_runs_aborted_total` | runs tués par opérateur |
| `scheduler_productions_ko_total` | productions terminées DONE_KO |

## Alertes (PrometheusRule `monitoring/app0000-scheduler`)
1. **SchedulerHeartbeatLost** (critical) — `scheduler_last_tick_seconds_ago > 95` pendant 3 m
   - Vérifs : pod `app0000/app` en CrashLoop ? Postgres joignable ? `kubectl logs -n app0000 deploy/app`
   - Action : redémarrer le pod ; le rattrapage des créneaux manqués suivra la politique du trigger.
2. **SchedulerProductionFailed** (warning) — `increase(scheduler_productions_ko_total[10m]) > 0`
   - Vérif : UI `Historique` (filtre chaîne + plage) puis ouvrir les runs KO avec la sortie.
   - Action : bouton **relancer** sur le run KO (retry) ou sur la production entière.

## Routage Alertmanager
Les deux alertes portent le label `application=app0000` : ajouter un receiver
Discord/Slack/mail ciblé par ce label dans les values `alertmanager.config`
du chart `monitoring-kube-prometheus` (pattern : `receivers → routes(match: application: app0000)`).

## Actions explosement opérateur (API + UI)
| Action | Endpoint |
|---|---|
| relancer un run | `POST /api/runs/{id}/rerun` |
| maintenir / libérer | `POST /api/runs/{id}/hold` · `release` |
| arrêter un run (kill réel) | `POST /api/runs/{id}/abort` |
| relancer / arrêter une production | `POST /api/productions/{id}/rerun` · `abort` |
| lancement manuel | `POST /api/triggers/{id}/fire` |

Header optionnel `X-Operator: <nom>` pour la traçabilité (audit).
