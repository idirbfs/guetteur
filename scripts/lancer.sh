#!/bin/sh
# Lance Guetteur sur cette machine. Accès à la base lus dans ~/.config/guetteur/env s'il existe.
# Usage : scripts/lancer.sh [répertoire de configuration] [réglages --guetteur.…]
# GUETTEUR_JAVA : options de la machine virtuelle (défaut -Xmx1g).
cd "$(dirname "$0")/.." || exit 1
if [ -f "$HOME/.config/guetteur/env" ]; then
    set -a
    . "$HOME/.config/guetteur/env"
    set +a
fi
# Le code de sortie 75 demande un redémarrage (rechargement de la configuration depuis Thruk).
# shortcut: tuer ce script seul laisse Java tourner ; installer une unité systemd (RestartForceExitStatus=75)
# quand Guetteur sera un service.
repertoire=$1
[ $# -gt 0 ] && shift
while :; do
    "${JAVA_HOME:+$JAVA_HOME/bin/}java" ${GUETTEUR_JAVA:--Xmx1g} -jar target/guetteur-0.0.1-SNAPSHOT.jar \
        --guetteur.configuration="${repertoire:-${GUETTEUR_CONFIGURATION:-exemples/charge}}" --guetteur.execution.active=true \
        --guetteur.execution.repertoires-plugins="/usr/lib/nagios/plugins,$PWD/scripts/plugins" "$@"
    code=$?
    [ "$code" -eq 75 ] || exit "$code"
done
