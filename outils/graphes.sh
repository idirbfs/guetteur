#!/bin/sh
# Graphes des mesures : InfluxDB et Grafana en conteneurs, liés à la boucle locale seulement.
# Grafana est en lecture anonyme : n'ouvrez pas ces ports sur le réseau sans ajouter une authentification.
# Usage : outils/graphes.sh [arreter]
set -e
ici=$(cd "$(dirname "$0")" && pwd)
docker rm -f guetteur-influxdb guetteur-grafana >/dev/null 2>&1 || true
[ "$1" = arreter ] && exit 0
docker run -d --name guetteur-influxdb --restart unless-stopped --network host \
    -e INFLUXDB_DB=guetteur -e INFLUXDB_HTTP_BIND_ADDRESS=127.0.0.1:8086 -e INFLUXDB_BIND_ADDRESS=127.0.0.1:8088 \
    -e INFLUXDB_HTTP_LOG_ENABLED=false -v guetteur-influxdb:/var/lib/influxdb influxdb:1.8-alpine >/dev/null
docker run -d --name guetteur-grafana --restart unless-stopped --network host \
    -e GF_SERVER_HTTP_ADDR=127.0.0.1 -e GF_AUTH_ANONYMOUS_ENABLED=true -e GF_AUTH_ANONYMOUS_ORG_ROLE=Viewer \
    -e GF_SECURITY_ADMIN_PASSWORD="$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')" \
    -e GF_ANALYTICS_REPORTING_ENABLED=false -e GF_ANALYTICS_CHECK_FOR_UPDATES=false \
    -v "$ici/graphes/sources:/etc/grafana/provisioning/datasources:ro" \
    -v "$ici/graphes/tableaux:/etc/grafana/provisioning/dashboards:ro" grafana/grafana-oss:latest >/dev/null
# un mois de mesures
for essai in $(seq 1 30); do
    curl -sf -o /dev/null http://127.0.0.1:8086/ping && break
    sleep 1
done
curl -sf -o /dev/null --data-urlencode \
    'q=CREATE RETENTION POLICY "un_mois" ON "guetteur" DURATION 30d REPLICATION 1 DEFAULT' http://127.0.0.1:8086/query
echo "Grafana : http://localhost:3000/d/guetteur"
