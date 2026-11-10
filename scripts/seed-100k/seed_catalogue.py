#!/usr/bin/env python3
"""Pousse le catalogue de jobs de charge dans l'ordonnanceur (via l'API REST).

Chaque job est créé par `POST /api/v1/jobs` : le catalogue passe donc par les
mêmes contrôles, le même audit et les mêmes contraintes que n'importe quel job
créé depuis l'UI. Le script est repris-able : les noms déjà présents sont
ignorés.

Sortie : un manifeste JSONL (nom -> identifiant, type, famille, résultat attendu)
que les scripts de vague et de rapport réutilisent.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import ErreurApi, Ordonnanceur  # noqa: E402
from catalogue import Job, charger_inventaire, construire_catalogue  # noqa: E402
from preparation import assurer_applications, assurer_variables  # noqa: E402

DOSSIER_SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".sortie")


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def assurer_applications_et_variables(api: Ordonnanceur, inv: dict) -> dict[str, int]:
    applications = assurer_applications(api, inv)
    assurer_variables(api, applications)
    return applications


def noms_existants(api: Ordonnanceur, applications: dict[str, int]) -> set[str]:
    """Noms de jobs déjà présents (reprise)."""
    connus: set[str] = set()
    for app_id in set(applications.values()):
        for job in api.jobs(app_id):
            connus.add(job["name"])
    return connus


def creer_job(api: Ordonnanceur, app_id: int, job: Job) -> dict:
    corps = {
        "applicationId": app_id,
        "name": job.nom,
        "description": job.description,
        "type": job.type,
        "taskPayload": job.payload,
        "timeoutSeconds": job.timeout,
        "retryCount": job.retry,
        "retryDelaySeconds": 30,
        "enabled": True,
    }
    return api.post("/jobs", corps)


def main() -> int:
    parseur = argparse.ArgumentParser(description="Seed du catalogue de jobs de charge")
    parseur.add_argument("--total", type=int, default=100_000, help="nombre de jobs à créer")
    parseur.add_argument("--travailleurs", type=int, default=32, help="requêtes HTTP en parallèle")
    parseur.add_argument("--sortie", default=DOSSIER_SORTIE, help="dossier du manifeste")
    parseur.add_argument("--sans-reprise", action="store_true", help="ne pas ignorer les jobs existants")
    args = parseur.parse_args()

    os.makedirs(args.sortie, exist_ok=True)
    inv = charger_inventaire()
    catalogue = construire_catalogue(inv, args.total)
    log(f"catalogue généré : {len(catalogue)} jobs")

    api = Ordonnanceur()
    applications = assurer_applications_et_variables(api, inv)

    deja_presents: set[str] = set()
    if not args.sans_reprise:
        log("recherche des jobs déjà présents…")
        deja_presents = noms_existants(api, applications)
        log(f"{len(deja_presents)} jobs déjà présents")

    a_creer = [j for j in catalogue if j.nom not in deja_presents]
    log(f"{len(a_creer)} jobs à créer")

    manifeste = os.path.join(args.sortie, "manifeste-catalogue.jsonl")
    deja_fait: set[str] = set()
    if os.path.exists(manifeste):
        with open(manifeste, encoding="utf-8") as f:
            for ligne in f:
                try:
                    deja_fait.add(json.loads(ligne)["nom"])
                except Exception:
                    continue
        log(f"manifeste existant : {len(deja_fait)} entrées")

    # Les identifiants déjà connus (reprise) sont recopiés tels quels dans le manifeste.
    id_par_nom: dict[str, int] = {}
    if deja_fait:
        with open(manifeste, encoding="utf-8") as f:
            for ligne in f:
                try:
                    entree = json.loads(ligne)
                    id_par_nom[entree["nom"]] = entree["id"]
                except Exception:
                    continue

    ecriture = open(manifeste, "a", encoding="utf-8")
    crees = 0
    erreurs = 0
    debut = time.time()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.travailleurs) as executeur:
        futures = {}
        for job in a_creer:
            if job.nom in id_par_nom:
                continue
            futures[executeur.submit(creer_job, api, applications[job.application], job)] = job

        total = len(futures)
        for i, futur in enumerate(concurrent.futures.as_completed(futures), start=1):
            job = futures[futur]
            try:
                resultat = futur.result()
                crees += 1
                id_par_nom[job.nom] = resultat["id"]
                ecriture.write(json.dumps({
                    "id": resultat["id"], "nom": job.nom, "type": job.type,
                    "application": job.application, "famille": job.famille,
                    "cle": job.cle, "attendu": job.attendu,
                }, ensure_ascii=False) + "\n")
            except ErreurApi as exc:
                erreurs += 1
                if erreurs <= 5:
                    log(f"erreur sur {job.nom} : {exc}")
            except Exception as exc:  # pragma: no cover - réseau
                erreurs += 1
                if erreurs <= 5:
                    log(f"exception sur {job.nom} : {exc}")
            if i % 2000 == 0:
                ecriture.flush()
                duree = time.time() - debut
                debit = crees / duree if duree else 0
                restant = (total - i) / debit if debit else 0
                log(f"{i}/{total} traités ({crees} créés, {erreurs} erreurs) — "
                    f"{debit:.0f}/s — reste ~{restant / 60:.1f} min")
    ecriture.flush()
    ecriture.close()

    log(f"terminé : {crees} jobs créés, {erreurs} erreurs, "
        f"{(time.time() - debut) / 60:.1f} min — manifeste : {manifeste}")
    return 0 if erreurs == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
