#!/usr/bin/env python3
"""Nettoyage des artefacts de campagne.

Supprime (sur demande explicite) :
- les jobs des applications de charge qui ne font pas partie du catalogue ;
- les chaînes de vague (`CHARGE-VAGUE-*`) ;
- les variables secrètes de campagne.

Le graphe de supervision (150 étapes) n'est jamais touché.
"""

from __future__ import annotations

import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import Ordonnanceur  # noqa: E402
from catalogue import charger_inventaire  # noqa: E402

DOSSIER_SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".sortie")


def log(message: str) -> None:
    print(message, flush=True)


def main() -> int:
    parseur = argparse.ArgumentParser(description="Nettoyage des artefacts de campagne")
    parseur.add_argument("--manifeste", default=os.path.join(DOSSIER_SORTIE, "manifeste-catalogue.jsonl"))
    parseur.add_argument("--jobs", action="store_true", help="supprime les jobs hors catalogue")
    parseur.add_argument("--chains", action="store_true", help="supprime les chaînes de vague")
    parseur.add_argument("--variables", action="store_true", help="supprime les variables de campagne")
    parseur.add_argument("--prefixe-chaine", default="CHARGE-VAGUE-")
    parseur.add_argument("--simuler", action="store_true", help="liste sans rien supprimer")
    args = parseur.parse_args()

    api = Ordonnanceur()
    inv = charger_inventaire()
    codes_charge = {a["code"] for a in inv["applications"]} - {"SUPERVISION-150"}

    if args.jobs:
        noms_catalogue: set[str] = set()
        if os.path.exists(args.manifeste):
            with open(args.manifeste, encoding="utf-8") as f:
                for ligne in f:
                    if ligne.strip():
                        noms_catalogue.add(json.loads(ligne)["nom"])
        log(f"catalogue de référence : {len(noms_catalogue)} noms")
        supprimes = 0
        for code in sorted(codes_charge):
            app_id = api.applications().get(code)
            if app_id is None:
                continue
            for job in api.jobs(app_id):
                if job["name"] in noms_catalogue:
                    continue
                if args.simuler:
                    log(f"  [simulé] job à supprimer : {job['name']} (id {job['id']})")
                else:
                    api.delete(f"/jobs/{job['id']}")
                supprimes += 1
        log(f"{supprimes} jobs hors catalogue")

    if args.chains:
        for chaine in api.chains():
            if not chaine["name"].startswith(args.prefixe_chaine):
                continue
            if args.simuler:
                log(f"  [simulé] chaîne à supprimer : {chaine['name']} (id {chaine['id']})")
            else:
                api.delete(f"/chains/{chaine['id']}")
                log(f"  chaîne supprimée : {chaine['name']} (id {chaine['id']})")

    if args.variables:
        for code in sorted(codes_charge | {"SUPERVISION-150"}):
            app_id = api.applications().get(code)
            if app_id is None:
                continue
            for variable in api.get("/variables", scope="APPLICATION", scopeId=app_id):
                if not variable["name"].startswith("MDP_"):
                    continue
                if args.simuler:
                    log(f"  [simulé] variable à supprimer : {code}/{variable['name']}")
                else:
                    api.delete(f"/variables/{variable['id']}")
                    log(f"  variable supprimée : {code}/{variable['name']}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
