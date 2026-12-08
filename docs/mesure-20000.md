# Mesure sur WSL : 20 000 services

Date : 2026-12-08. 16 cœurs, 15 Go, `paralleles=200`. Guetteur **et les cibles** (NRPE, SNMP, Apache) sur la même
machine, avec minikube démarré à côté. Plugins : `check_ping`, `check_tcp`, `check_nrpe`, `check_snmp`, `check_dummy`.

| Charge | Lancés par seconde | Retard p99 | Créneaux sautés | Durée moyenne | CPU libre |
|---|---|---|---|---|---|
| 22 000 par minute (intervalle 60 s) | 367 | 1 ms | 0 | 18 ms | environ 80 % |
| 110 000 demandés (intervalle 12 s) | environ 975 | environ 16 s | environ 29 000 par 30 s | environ 200 ms | moins de 10 % |

- La charge actuelle (20 000 par minute) tient largement.
- La cible (100 000 par minute) **ne tient pas** sur cette machine : elle plafonne vers 58 000 par minute.
- Thruk affiche ses pages en moins d'une seconde avec 20 000 services (mesuré à 22 000 par minute).

Mesure à 100 000 reprise ensuite : voir `mesure-100000.md`.

Limites : cibles locales qui répondent aussitôt (aucune latence réseau, aucun délai dépassé), plugins surtout en C.
Des scripts Perl ou Python coûteraient plus cher. Les cibles consomment elles aussi du CPU de la machine. Un seul
réglage de parallélisme essayé.

## Rejouer

```bash
python3 scripts/generer-config.py                 # exemples/charge
mvn package
java -jar target/guetteur-0.0.1-SNAPSHOT.jar --guetteur.configuration=exemples/charge --guetteur.execution.active=true
```

Le journal donne un bilan toutes les 30 s. Prérequis : `monitoring-plugins-standard`, `nagios-nrpe-server` et
`snmpd`, tous liés à `127.0.0.1`.
