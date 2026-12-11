# Thruk (interface web) pour Guetteur. Il tourne dans le pod de Guetteur et lit Livestatus en 127.0.0.1:6558.
# Paquets Thruk du dépôt « home:naemon » (le même que sur WSL). Apache sert l'interface sur le port 8080, sans root.
FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates \
 && rm -rf /var/lib/apt/lists/*

COPY home-naemon.asc /etc/apt/keyrings/home-naemon.asc
RUN echo "deb [signed-by=/etc/apt/keyrings/home-naemon.asc] https://download.opensuse.org/repositories/home:/naemon/xUbuntu_24.04/ ./" \
      > /etc/apt/sources.list.d/home-naemon.list \
 && apt-get update \
 && apt-get install -y --no-install-recommends thruk-base apache2 libapache2-mod-fcgid \
 && rm -rf /var/lib/apt/lists/*

COPY guetteur.conf /etc/thruk/thruk_local.d/guetteur.conf
COPY apache-guetteur.conf /etc/apache2/conf-available/guetteur.conf

# Apache sans root : port 8080, journaux sur la sortie, fichiers d'exécution dans /tmp.
RUN a2enmod fcgid headers deflate alias >/dev/null \
 && a2enconf thruk guetteur >/dev/null \
 && sed -i 's/^Listen 80$/Listen 8080/' /etc/apache2/ports.conf \
 && a2dissite 000-default >/dev/null \
 && for droit in authorized_for_system_information authorized_for_all_services authorized_for_all_hosts authorized_for_all_service_commands authorized_for_all_host_commands; do sed -i "s/^$droit=.*/$droit=thrukadmin/" /etc/thruk/cgi.cfg; done \
 && a2disconf other-vhosts-access-log thruk_cookie_auth_vhost >/dev/null \
 && sed -i 's#/var/run/apache2#/tmp/apache2#; s#/var/log/apache2#/tmp/apache2#; s#/var/lock/apache2#/tmp/apache2#' /etc/apache2/envvars \
 && mkdir -p /var/lib/apache2/fcgid \
 && chown -R www-data:www-data /var/lib/thruk /var/cache/thruk /var/log/thruk /var/lib/apache2 /etc/thruk/plugins/plugins-enabled 2>/dev/null || true

USER www-data
EXPOSE 8080
# /tmp/apache2 (pid, verrous, socket fcgid) est créé au démarrage : /tmp est un volume vide en Kubernetes.
CMD ["sh", "-c", "mkdir -p /tmp/apache2 && exec apache2ctl -D FOREGROUND"]
