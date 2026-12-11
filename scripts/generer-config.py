#!/usr/bin/env python3
"""Génère une configuration fictive au format Shinken : un dossier par application, hosts.cfg et services.cfg.

Toutes les cibles sont sur la boucle locale (127.0.0.0/8) : aucun contrôle ne sort de la machine.
Par défaut : 200 applications x 10 hôtes x 10 services = 20 000 services et 2 000 hôtes.
NRPE, SNMP et HTTP n'écoutant que sur 127.0.0.1, ces contrôles visent cette adresse.
"""
import argparse
import pathlib

COMMUNS = """$USER1$=/usr/lib/nagios/plugins

define command {
    command_name check_ping
    command_line $USER1$/check_ping -H $HOSTADDRESS$ -w $ARG1$ -c $ARG2$ -p 1
}
define command {
    command_name check_tcp_local
    command_line $USER1$/check_tcp -H 127.0.0.1 -p $ARG1$
}
define command {
    command_name check_nrpe
    command_line $USER1$/check_nrpe -H 127.0.0.1 -c $ARG1$
}
define command {
    command_name check_snmp
    command_line $USER1$/check_snmp -H 127.0.0.1 -C public -P 2c -o $ARG1$
}
define command {
    command_name check_dummy
    command_line $USER1$/check_dummy $ARG1$ "$ARG2$"
}
define command {
    command_name notifier-fichier
    command_line $USER2$/notifier-fichier $USER3$ "$NOTIFICATIONTYPE$" "$CONTACTNAME$" "$HOSTNAME$" "$SERVICEDESC$" "$SERVICESTATE$$HOSTSTATE$" "$NOTIFICATIONNUMBER$"
}
define contact {
    name                          modele-contact
    host_notification_commands    notifier-fichier
    service_notification_commands notifier-fichier
    host_notification_options     d,u,r,f,s
    service_notification_options  c,r,f,s
    register                      0
}
define contactgroup {
    contactgroup_name astreinte
    alias             Astreinte
}
define contact {
    use           modele-contact
    contact_name  responsable
    alias         Responsable d'astreinte
    email         responsable@example.test
    contactgroups astreinte
}
define host {
    name                modele-hote
    check_command       check_ping!100,20%!500,60%
    check_interval      1
    retry_interval      0.5
    max_check_attempts  3
    notification_interval 60
    register            0
}
define service {
    name                modele-service
    check_interval      1
    retry_interval      0.5
    max_check_attempts  3
    register            0
}
"""


def services(application, numero):
    """Les dix services d'un hôte. Quelques WARNING et CRITICAL volontaires pour que Thruk ait de quoi montrer."""
    etat_metier = "1!WARNING - file d'attente chargée" if numero == 3 and application % 5 == 0 else "0!OK - traitement"
    etat_disque = "2!CRITICAL - disque plein" if numero == 7 and application % 20 == 0 else "0!OK - disque"
    return [
        ("ping", "check_ping!100,20%!500,60%"),
        ("http", "check_tcp_local!80"),
        ("agent nrpe", "check_tcp_local!5666"),
        ("charge", "check_nrpe!check_load"),
        ("utilisateurs", "check_nrpe!check_users"),
        ("processus", "check_nrpe!check_total_procs"),
        ("uptime snmp", "check_snmp!.1.3.6.1.2.1.1.3.0"),
        ("traitement", "check_dummy!" + etat_metier),
        ("disque", "check_dummy!" + etat_disque),
        ("certificat", "check_dummy!0!OK - certificat valide"),
    ]


EQUIPES = 10
TYPES = {"ping": "reseau", "http": "web", "agent nrpe": "systeme", "charge": "systeme", "utilisateurs": "systeme",
         "processus": "systeme", "uptime snmp": "reseau", "traitement": "metier", "disque": "systeme",
         "certificat": "web"}


def equipes():
    """Dix équipes, chacune avec un contact : l'application N est suivie par l'équipe (N - 1) modulo 10 + 1."""
    blocs = []
    for e in range(1, EQUIPES + 1):
        blocs.append(f"define contactgroup {{\n    contactgroup_name equipe-{e:02d}\n    alias             Équipe {e:02d}\n}}\n"
                     f"define contact {{\n    use           modele-contact\n    contact_name  agent-{e:02d}\n"
                     f"    email         agent-{e:02d}@example.test\n    contactgroups equipe-{e:02d}\n}}\n")
    for groupe in sorted(set(TYPES.values())):
        blocs.append(f"define servicegroup {{\n    servicegroup_name {groupe}\n}}\n")
    return "\n".join(blocs)


def main():
    arguments = argparse.ArgumentParser(description=__doc__)
    arguments.add_argument("sortie", nargs="?", default="exemples/charge", type=pathlib.Path)
    arguments.add_argument("--applications", type=int, default=200)
    arguments.add_argument("--hotes", type=int, default=10, help="hôtes par application")
    arguments.add_argument("--replicas", type=int, default=1,
                           help="nombre de Guetteur qui se partagent la charge : chaque application (parents compris) va entière "
                                "sur un réplica, par la variable _REPLICA ; 1 : aucune étiquette")
    arguments.add_argument("--intervalle", type=float, default=1, help="minutes entre deux contrôles")
    options = arguments.parse_args()
    if not (0 < options.applications <= 5000 and 0 < options.hotes <= 254):
        arguments.error("applications : entre 1 et 5000 ; hôtes : entre 1 et 254")
    if options.sortie.exists() and any(options.sortie.iterdir()):
        arguments.error(f"{options.sortie} n'est pas vide : le supprimer d'abord")

    communs = options.sortie / "communs"
    communs.mkdir(parents=True, exist_ok=True)
    modeles = COMMUNS.replace("check_interval      1\n", f"check_interval      {options.intervalle}\n")
    (communs / "communs.cfg").write_text(modeles, encoding="utf-8")
    (communs / "equipes.cfg").write_text(equipes(), encoding="utf-8")
    # $USER2$ : plugins du dépôt ; $USER3$ : fichier où les notifications fictives sont écrites
    depot = pathlib.Path(__file__).resolve().parent
    (communs / "resource.cfg").write_text(f"$USER2$={depot / 'plugins'}\n"
                                          f"$USER3$={options.sortie.resolve() / 'notifications.log'}\n",
                                          encoding="utf-8")
    for a in range(1, options.applications + 1):
        dossier = options.sortie / "applications" / f"app-{a:03d}"
        dossier.mkdir(parents=True, exist_ok=True)
        equipe = (a - 1) % EQUIPES + 1
        # les hôtes d'une application sont liés par leur parent : ils ne peuvent pas être sur deux réplicas
        replica = f"    _REPLICA       {(a - 1) % options.replicas}\n" if options.replicas > 1 else ""
        hotes = [f"define hostgroup {{\n    hostgroup_name app-{a:03d}\n    alias          Application {a:03d}\n}}\n"]
        definitions = []
        for h in range(1, options.hotes + 1):
            nom = f"app{a:03d}-srv{h:02d}"
            # le premier serveur de chaque application est le parent des autres
            parent = f"    parents        app{a:03d}-srv01\n" if h > 1 else ""
            hotes.append(f"define host {{\n    use            modele-hote\n    host_name      {nom}\n"
                         f"    alias          Application {a:03d} serveur {h:02d}\n    address        127.{10 + (a - 1) // 254}.{(a - 1) % 254 + 1}.{h}\n"
                         f"    hostgroups     app-{a:03d}\n    contact_groups equipe-{equipe:02d}\n{parent}{replica}}}\n")
            for description, commande in services(a, h):
                definitions.append(f"define service {{\n    use                 modele-service\n"
                                   f"    host_name           {nom}\n    service_description {description}\n"
                                   f"    check_command       {commande}\n"
                                   f"    servicegroups       {TYPES[description]}\n}}\n")
        (dossier / "hosts.cfg").write_text("\n".join(hotes), encoding="utf-8")
        (dossier / "services.cfg").write_text("\n".join(definitions), encoding="utf-8")
    total = options.applications * options.hotes
    print(f"{options.sortie} : {options.applications} applications, {total} hôtes, {total * 10} services")


if __name__ == "__main__":
    main()
