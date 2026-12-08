#!/bin/sh
# Prépare l'outil de configuration de Thruk (« Config Tool ») sur cette machine. À relancer après chaque build.
# Thruk (www-data) modifie alors les fichiers de /srv/guetteur/conf, les fait vérifier puis demande le redémarrage.
#
# Sécurité : qui modifie la configuration choisit les plugins exécutés et leurs arguments, sous le compte qui fait
# tourner Guetteur ; certains plugins (check_log) écrivent des fichiers. En production, ce compte doit être dédié,
# sans sudo.
#
# Usage : outils/configtool.sh [répertoire de configuration à copier la première fois]
set -e
cd "$(dirname "$0")/.."
source_conf=${1:-exemples/charge}
destination=/srv/guetteur
java=/usr/lib/jvm/java-25-openjdk-amd64/bin/java

sudo install -d -m 755 "$destination"
if [ ! -d "$destination/conf" ]; then
    sudo install -d -m 2775 -o "$(id -un)" -g www-data "$destination/conf"
    tar -C "$source_conf" --exclude='*.log' -cf - . | tar -C "$destination/conf" --no-same-permissions -xf -
    sudo chgrp -R www-data "$destination/conf"
    sudo chmod -R g+w "$destination/conf"
fi
sudo install -m 644 target/guetteur-0.0.1-SNAPSHOT.jar "$destination/guetteur.jar"

sudo tee "$destination/verifier" >/dev/null <<FIN
#!/bin/sh
exec $java -jar $destination/guetteur.jar --verifier $destination/conf
FIN
sudo tee "$destination/recharger" >/dev/null <<'FIN'
#!/usr/bin/env python3
import socket, time
with socket.create_connection(("127.0.0.1", 6558), 5) as s:
    s.sendall(b"COMMAND [%d] RESTART_PROCESS\n\n" % int(time.time()))
print("Redémarrage demandé à Guetteur")
FIN
sudo chmod 755 "$destination/verifier" "$destination/recharger"

sudo tee /etc/thruk/thruk_local.d/guetteur.conf >/dev/null <<FIN
<Component Thruk::Backend>
  <peer>
    name = Guetteur
    id = guetteur
    type = livestatus
    <options>
      peer = 127.0.0.1:6558
    </options>
    <configtool>
      obj_dir        = $destination/conf
      obj_check_cmd  = $destination/verifier 2>&1
      obj_reload_cmd = $destination/recharger 2>&1
    </configtool>
  </peer>
</Component>
FIN
# le Config Tool et le redémarrage sont réservés à l'administrateur
for droit in authorized_for_configuration_information authorized_for_system_commands; do
    sudo sed -i "s/^$droit=.*/$droit=thrukadmin/" /etc/thruk/cgi.cfg
done
sudo systemctl reload apache2
echo "Config Tool prêt. Lancer Guetteur avec GUETTEUR_CONFIGURATION=$destination/conf"
