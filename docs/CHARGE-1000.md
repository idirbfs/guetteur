# Montée en charge : 1000 tâches simultanées

Objet : voir le moteur tenir ~1000 tâches en cours en même temps (200 pods K8S, ~500 jobs SHELL sur le pod du back, ~300 jobs SSH), avec des déclencheurs CRON très rapprochés.

## Réglages temporaires (`k8s/deployment.yaml`, section « Montée en charge »)
| Variable | Valeur de test | Valeur d'origine |
|---|---|---|
| `SCHEDULER_WORKER_THREADS` | 1000 (#125 : 1000 runs SHELL simultanés ; 400 avant) | 8 |
| `SCHEDULER_K8S_MAX_CONCURRENT` | 200 | 40 |
| `SCHEDULER_K8S_DISPATCH_THREADS` | 32 | 16 |
| `SCHEDULER_SSH_ENABLED` | true | false |
| `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` | 60 | 10 (défaut Hikari) |
| `JAVA_TOOL_OPTIONS` | `-XX:MaxRAMPercentage=65` | (défaut : 25 %) |
| ressources du pod | 1 CPU / 1,5 Gi demandés, 3 CPU / 4 Gi max (#125 ; 1 Gi / 3 Gi avant) | 250 m / 512 Mi, 1 CPU / 1 Gi |

À retirer après le test (PR de retour aux valeurs d'origine).

## Cible SSH de test (hors dépôt)
`kubectl -n app0000 get deploy,svc,secret -l charge-test=ssh` ; le secret `chargeload-ssh` porte le mot de passe de l'utilisateur `charge`. Suppression : `kubectl -n app0000 delete deploy,svc -l charge-test=ssh` puis `kubectl -n app0000 delete secret chargeload-ssh`.

## Limite du cluster
110 pods par nœud (330 au total) : au plus ~240 pods peuvent tourner ensemble en plus de l'existant.
