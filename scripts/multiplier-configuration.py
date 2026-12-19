#!/usr/bin/env python3
"""Multiplie la supervision réelle pour un essai de charge : chaque hôte (avec ses services) est cloné FACTEUR - 1 fois.

Les clones visent les mêmes cibles que l'original (mêmes adresses, mêmes commandes) : le contrôle est réel, seule leur
quantité change. Ils s'appellent « <hôte>-x002 » à « <hôte>-x<FACTEUR> », sans groupe, sans parent, sans épinglage
(_REPLICA) et sans notification : une vraie panne ne doit pas prévenir cent fois.

Seuls les services listés par --exclure sont laissés de côté : un fichier « hote;service » (un par ligne, la sortie de Livestatus
« Columns: host_name description », filtrée sur state != 0). On ne multiplie pas les pannes. Un hôte sans service à cloner
n'est pas cloné.

Usage : scripts/multiplier-configuration.py --facteur 100 --exclure non-ok.txt --sortie charge-x100.cfg [REPERTOIRE]
"""
import argparse
import pathlib
import re
import sys

BLOC = re.compile(r"define (host|service) \{(.*?)\n\}\n", re.S)


def champs(corps):
    """Les lignes « nom valeur » d'un bloc, dans l'ordre."""
    lignes = []
    for ligne in corps.strip("\n").split("\n"):
        morceaux = ligne.strip().split(None, 1)
        if morceaux and not morceaux[0].startswith("#"):
            lignes.append((morceaux[0], morceaux[1] if len(morceaux) > 1 else ""))
    return lignes


def ecrire(type_, lignes):
    largeur = max(len(n) for n, _ in lignes) + 2
    return "define %s {\n%s}\n" % (type_, "".join("    %s%s\n" % (n.ljust(largeur), v) for n, v in lignes))


def lire(repertoire):
    hotes, services = {}, {}
    for fichier in sorted(pathlib.Path(repertoire).rglob("*.cfg")):
        for type_, corps in BLOC.findall(fichier.read_text()):
            c = champs(corps)
            d = dict(c)
            if d.get("register") == "0" or "name" in d and "host_name" not in d and "service_description" not in d:
                continue  # un modèle
            if type_ == "host":
                hotes[d["host_name"]] = c
            else:
                services.setdefault(d["host_name"], []).append(c)
    return hotes, services


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("repertoire", nargs="?", default="k8s/configuration")
    p.add_argument("--facteur", type=int, required=True, help="nombre total d'exemplaires de chaque hôte, l'original compris")
    p.add_argument("--exclure", default="", help="fichier « hote;service » : services à ne pas cloner")
    p.add_argument("--sans-commande", action="append", default=[],
                   help="ne pas cloner les services dont la commande commence par ce nom (répétable), par exemple check_nrpe_cmd : "
                        "cent clones d'un service NRPE saturent l'agent de la machine (« Connection reset », charge qui monte)")
    p.add_argument("--sortie", required=True)
    a = p.parse_args()
    exclus = set()
    if a.exclure:
        for ligne in pathlib.Path(a.exclure).read_text().splitlines():
            h, _, rest = ligne.partition(";")
            d = rest.split(";")[0]
            if h and d:
                exclus.add((h.strip(), d.strip()))
    hotes, services = lire(a.repertoire)
    sortie = ["# Essai de charge : %d exemplaires de chaque hôte (généré par scripts/multiplier-configuration.py).\n"
              "# Supprimer ce fichier du NFS ramène la supervision à l'original.\n" % a.facteur]
    nb_hotes = nb_services = 0
    for nom, hote in hotes.items():
        a_cloner = [s for s in services.get(nom, []) if (nom, dict(s)["service_description"]) not in exclus
                    and not any(dict(s).get("check_command", "").split("!")[0] == c for c in a.sans_commande)]
        if not a_cloner:
            continue
        for k in range(2, a.facteur + 1):
            clone = "%s-x%03d" % (nom, k)
            lignes = [(n, clone if n == "host_name" else v + " x%03d" % k if n == "alias" else v) for n, v in hote
                      if n not in ("hostgroups", "parents", "_REPLICA", "contact_groups")]
            sortie.append(ecrire("host", lignes + [("notifications_enabled", "0")]))
            nb_hotes += 1
            for s in a_cloner:
                lignes = [(n, clone if n == "host_name" else v) for n, v in s
                          if n not in ("servicegroups", "contact_groups")]
                sortie.append(ecrire("service", lignes + [("notifications_enabled", "0")]))
                nb_services += 1
    pathlib.Path(a.sortie).write_text("\n".join(sortie))
    print("%d hôtes et %d services ajoutés dans %s" % (nb_hotes, nb_services, a.sortie), file=sys.stderr)


if __name__ == "__main__":
    main()
