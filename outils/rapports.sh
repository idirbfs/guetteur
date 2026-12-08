#!/bin/sh
# Rapports PDF de Thruk sur cette machine (Ubuntu). Télécharge Puppeteer et Chrome depuis internet.
# Le script d'installation fourni par Thruk prend la dernière version de Puppeteer, qui refuse Node 20 : la version
# est ici figée, et npm tourne sans les droits root.
set -e
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q thruk-plugin-reporting libatk1.0-0t64 libatk-bridge2.0-0t64 \
    libgbm1 libnspr4 libnss3 libxcomposite1 libxdamage1 libxkbcommon0 libxrandr2 libasound2t64 libpango-1.0-0
node=$(command -v node) || { echo "Node 20 ou plus est requis" >&2; exit 1; }
travail=$(mktemp -d)
trap 'rm -rf "$travail"' EXIT
(
    cd "$travail"
    echo '{}' > package.json
    PUPPETEER_CACHE_DIR="$travail/chromium" npm install --no-audit --no-fund progress puppeteer@24
    PUPPETEER_CACHE_DIR="$travail/chromium" npx puppeteer browsers install chrome
    mkdir -p node/bin
    cp "$node" node/bin/node
)
sudo rm -rf /var/lib/thruk/puppeteer
sudo cp -r "$travail" /var/lib/thruk/puppeteer
sudo chown -R root:root /var/lib/thruk/puppeteer
sudo chmod -R a+rX /var/lib/thruk/puppeteer
sudo systemctl restart apache2
