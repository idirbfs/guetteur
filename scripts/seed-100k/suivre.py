#!/usr/bin/env python3
"""Suivi de la campagne : scrutation courte (15 s) des productions actives.

Usage : python3 suivre.py [production_id ...]
Sans argument, suit toutes les productions non terminales.
"""

from __future__ import annotations

import os
import sys
import time
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import Ordonnanceur  # noqa: E402

INTERVALLE = 15
TERMINALES = ("DONE_OK", "DONE_KO", "ABORTED")


def main() -> int:
    api = Ordonnanceur()
    cibles = [int(a) for a in sys.argv[1:]]
    debut = time.time()
    while True:
        if not cibles:
            page = api.get("/productions", page=0, size=100)
            cibles = [p["id"] for p in page.get("items", [])
                      if p["status"] in ("PENDING", "RUNNING")]
            if not cibles:
                print("aucune production active")
                return 0
        tous_finis = True
        lignes = []
        for pid in cibles:
            runs = api.runs(pid)
            compte = Counter(r["status"] for r in runs)
            lignes.append(f"  prod {pid}: {dict(compte)}")
            if any(r["status"] not in TERMINALES for r in runs):
                tous_finis = False
        print(f"[{time.strftime('%H:%M:%S')}] " + " | ".join(lignes), flush=True)
        if tous_finis:
            print("toutes les productions suivies sont terminées")
            return 0
        if time.time() - debut > 3600:
            print("délai de suivi dépassé")
            return 1
        time.sleep(INTERVALLE)


if __name__ == "__main__":
    raise SystemExit(main())
