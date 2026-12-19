#!/usr/bin/env python3
"""Génère une charge de contrôles sans cible : des hôtes et des services qui lancent `check_dummy` (un vrai processus, aucune connexion réseau).

Sert à pousser le nombre de contrôles par minute sans toucher aux machines surveillées. Tout est dans un fichier, déposé à côté des
autres .cfg de l'application (voir docs/exploitation/configuration-nfs.md) ; le supprimer rend la supervision à l'état normal.

Usage : scripts/charge-dummy.py --hotes 10000 --services-par-hote 9 --sortie charge-dummy.cfg
        100 000 contrôles par minute = 10 000 hôtes x (1 contrôle d'hôte + 9 services) à 1 minute d'intervalle.
"""
import argparse
import pathlib

ENTETE = """# Charge sans cible : {hotes} hôtes, {services} services, un contrôle par minute chacun (scripts/charge-dummy.py).
# Supprimer ce fichier rend la supervision à l'état normal.
define command {{
    command_name check_dummy_charge
    command_line $USER1$/check_dummy 0 "OK - charge"
}}
define host {{
    name                  charge-modele-hote
    check_command         check_dummy_charge
    check_interval        {intervalle}
    retry_interval        {intervalle}
    max_check_attempts    3
    notifications_enabled 0
    register              0
}}
define service {{
    name                  charge-modele-service
    check_interval        {intervalle}
    retry_interval        {intervalle}
    max_check_attempts    3
    notifications_enabled 0
    register              0
}}
"""


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--hotes", type=int, required=True)
    p.add_argument("--services-par-hote", type=int, required=True)
    p.add_argument("--intervalle", default="1", help="minutes entre deux contrôles (défaut 1)")
    p.add_argument("--sortie", required=True)
    a = p.parse_args()
    morceaux = [ENTETE.format(hotes=a.hotes, services=a.hotes * a.services_par_hote, intervalle=a.intervalle)]
    for h in range(1, a.hotes + 1):
        nom = "charge-%05d" % h
        morceaux.append("define host {\n    use charge-modele-hote\n    host_name %s\n    address 127.0.0.1\n}\n" % nom)
        for s in range(1, a.services_par_hote + 1):
            morceaux.append("define service {\n    use charge-modele-service\n    host_name %s\n    service_description Dummy %02d\n"
                            "    check_command check_dummy_charge\n}\n" % (nom, s))
    pathlib.Path(a.sortie).write_text("".join(morceaux))


if __name__ == "__main__":
    main()
