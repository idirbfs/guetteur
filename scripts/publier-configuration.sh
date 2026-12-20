#!/bin/sh
# Publie les .cfg de supervision (charts/guetteur/files/configuration/) sur le NFS que Guetteur lit : /mnt/backups/guetteur-config/<application>/ sur « laptop ».
# Guetteur les voit au plus une minute plus tard (deux lectures identiques de suite), les valide avec le reste, puis les active à chaud.
# Usage : scripts/publier-configuration.sh [application]   (défaut : homelab)
set -e
cd "$(dirname "$0")/.."
application=${1:-homelab}
serveur=${GUETTEUR_NFS_SERVEUR:-laptop}
dossier=/mnt/backups/guetteur-config/$application
jar=$(ls target/guetteur-*.jar 2>/dev/null | head -1)
if [ -n "$jar" ]; then
    java -jar "$jar" --verifier charts/guetteur/files/configuration 3 dynamique
else
    echo "pas de jar (mvn package) : validation ignorée" >&2
fi
ssh "$serveur" "mkdir -p $dossier"
# les fichiers du dépôt sont copiés ; un fichier retiré du dépôt reste sur le NFS tant qu'on ne le supprime pas à la main
scp -q charts/guetteur/files/configuration/*.cfg "$serveur:$dossier/"
ssh "$serveur" "cd $dossier && chmod 644 *.cfg; ls -l"
echo "publié dans $serveur:$dossier"
