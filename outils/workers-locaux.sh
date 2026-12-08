#!/bin/sh
# Prépare deux workers et un certificat pour un essai sur cette machine, dans ~/.config/guetteur/workers.
# Usage : outils/workers-locaux.sh [zone]   (puis les commandes affichées)
set -e
zone=${1:-dmz}
dossier=$HOME/.config/guetteur/workers
keytool="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
umask 077
mkdir -p "$dossier"
if [ ! -f "$dossier/serveur.p12" ]; then
    mot=$(openssl rand -hex 24)
    printf '%s' "$mot" > "$dossier/mot-de-passe"
    "$keytool" -genkeypair -keyalg EC -alias guetteur -dname CN=guetteur -ext SAN=ip:127.0.0.1 -validity 365 \
        -storetype PKCS12 -keystore "$dossier/serveur.p12" -storepass "$mot"
    "$keytool" -exportcert -rfc -alias guetteur -keystore "$dossier/serveur.p12" -storepass "$mot" \
        -file "$dossier/serveur.pem"
fi
: > "$dossier/jetons"
for nom in worker-1 worker-2; do
    [ -f "$dossier/$nom.jeton" ] || openssl rand -hex 32 > "$dossier/$nom.jeton"
    printf '%s;%s;%s\n' "$nom" "$zone" "$(tr -d '\n' < "$dossier/$nom.jeton" | sha256sum | cut -d' ' -f1)" >> "$dossier/jetons"
done
cat <<FIN
À ajouter à ~/.config/guetteur/env :
  GUETTEUR_WORKERS_PORT=6600
  GUETTEUR_WORKERS_JETONS=$dossier/jetons
  GUETTEUR_WORKERS_MAGASIN=$dossier/serveur.p12
  GUETTEUR_WORKERS_MOTDEPASSE="\$(cat $dossier/mot-de-passe)"
Un worker :
  java -jar target/guetteur-0.0.1-SNAPSHOT.jar --worker --serveur=127.0.0.1:6600 --nom=worker-1 \\
      --jeton-fichier=$dossier/worker-1.jeton --ca=$dossier/serveur.pem
FIN
