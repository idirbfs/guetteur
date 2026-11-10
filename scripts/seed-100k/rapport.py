#!/usr/bin/env python3
"""Bilan de la campagne de charge : volume de jobs, exécutions, statuts, échecs.

Deux sources : l'API (rapide pour les productions et les runs) et, si le
cluster est joignable, une lecture SQL directe pour compter les jobs (100 000
lignes ne passent pas Maltesse côté API).
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import Ordonnanceur  # noqa: E402


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def sql(master: str, requete: str) -> list[str]:
    commande = (
        f"kubectl -n app0000 exec postgres-0 -- env "
        f"PGPASSWORD=$(kubectl -n app0000 get secret scheduler-db -o jsonpath='{{.data.DB_PASSWORD}}' | base64 -d) "
        f"psql -U scheduler -d scheduler -tAc \"{requete}\""
    )
    sortie = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", master, commande],
        capture_output=True, text=True, timeout=120,
    )
    if sortie.returncode != 0:
        return []
    return [l for l in sortie.stdout.splitlines() if l.strip()]


def main() -> int:
    parseur = argparse.ArgumentParser(description="Bilan de la campagne de charge")
    parseur.add_argument("--master", default="master", help="hôte ssh du nœud maître Kubernetes")
    parseur.add_argument("--sortie", default=os.path.join(
        os.path.dirname(os.path.abspath(__file__)), ".sortie"))
    args = parseur.parse_args()

    api = Ordonnanceur()
    rapport: dict = {"genere_le": time.strftime("%Y-%m-%d %H:%M:%S")}

    # ---- Inventaire des applications ----
    applications = api.applications()
    rapport["applications"] = applications

    # ---- Compteurs SQL (si le cluster répond) ----
    lignes = sql(args.master, "select 'jobs='||count(*) from job")
    if lignes:
        compte = {}
        for requete in (
            "select 'jobs', count(*) from job",
            "select 'jobs_par_type', type, count(*) from job group by type",
            "select 'chains', count(*) from chain",
            "select 'steps', count(*) from chain_step",
            "select 'dependencies', count(*) from chain_dependency",
            "select 'productions', count(*) from production",
            "select 'productions_par_statut', status, count(*) from production group by status",
            "select 'runs', count(*) from run",
            "select 'runs_par_statut', status, count(*) from run group by status",
            "select 'runs_par_type', j.type, r.status, count(*) from run r join job j on j.id=r.job_id group by 1,2,3",
            "select 'duree_moyenne_s', round(avg(extract(epoch from (r.ended_at - r.started_at))))::int, 2 "
            "from run r where r.ended_at is not null and r.started_at is not null",
            "select 'duree_max_s', round(max(extract(epoch from (r.ended_at - r.started_at))))::int, 2 "
            "from run r where r.ended_at is not null and r.started_at is not null",
        ):
            for l in sql(args.master, requete):
                rapport.setdefault("sql", []).append(l)
        log("compteurs SQL lus")
    else:
        log("cluster inaccessible : compteurs SQL indisponibles")

    # ---- Productions récentes ----
    try:
        productions = api.productions(page=0, size=200)
        rapport["productions_recentes"] = {
            "total": productions.get("total"),
            "items": [
                {"id": p["id"], "chaine": p["chain"]["name"], "statut": p["status"],
                 "date": p.get("dateProduction")}
                for p in productions.get("items", [])[:25]
            ],
        }
    except Exception as exc:  # pragma: no cover
        rapport["productions_recentes"] = {"erreur": str(exc)}

    # ---- Bilan des vagues (fichier local) ----
    bilan = os.path.join(args.sortie, "bilan-vagues.json")
    if os.path.exists(bilan):
        with open(bilan, encoding="utf-8") as f:
            rapport["vagues"] = json.load(f)

    # ---- Sortie ----
    os.makedirs(args.sortie, exist_ok=True)
    chemin = os.path.join(args.sortie, "bilan-campagne.json")
    with open(chemin, "w", encoding="utf-8") as f:
        json.dump(rapport, f, ensure_ascii=False, indent=2)

    print("\n=== Bilan de la campagne ===")
    for ligne in rapport.get("sql", []):
        print(" ", ligne)
    if "productions_recentes" in rapport and "items" in rapport["productions_recentes"]:
        print(f" productions (total) : {rapport['productions_recentes']['total']}")
    for vague in rapport.get("vagues", []):
        compte = Counter(vague.get("compte", {}))
        print(f" vague {vague.get('vague')} : {dict(compte)} — {vague.get('nb_echecs', 0)} échecs")
    print(f"\n rapport : {chemin}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
