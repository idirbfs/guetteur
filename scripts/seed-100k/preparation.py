"""Préparation commune : applications et variables secrètes.

Les mots de passe ne sont jamais écrits dans le dépôt : ils viennent de
l'environnement (`MDP_AIRFLOW`, `MDP_SCHEDULER`) et sont stockés dans
l'ordonnanceur comme variables **secrètes** (masquées dans l'API, l'UI et
l'audit).
"""

from __future__ import annotations

import os

from api import Ordonnanceur

VARIABLES_ATTENDUES = {
    "MDP_AIRFLOW": "mot de passe du rôle airflow sur la VM PostgreSQL (192.168.1.13)",
    "MDP_SCHEDULER": "mot de passe du rôle scheduler sur le PostgreSQL du cluster",
}


def assurer_applications(api: Ordonnanceur, inv: dict) -> dict[str, int]:
    """Crée les applications manquantes et renvoie l'index code -> identifiant."""
    index: dict[str, int] = dict(api.applications())
    for app in inv["applications"]:
        if app["code"] in index:
            continue
        index[app["code"]] = api.creer_application(app["code"], app["nom"], app["nom"])
    return index


def assurer_variables(api: Ordonnanceur, applications: dict[str, int], variables: dict[str, str] | None = None) -> None:
    """Crée les variables secrètes attendues par les jobs de sauvegarde."""
    variables = variables or {nom: os.environ.get(nom) for nom in VARIABLES_ATTENDUES}
    # Les variables sont résolues depuis l'APPLICATION DE LA CHAÎNE (et non celle du job) :
    # toute application qui porte une chaîne exécutant des jobs de sauvegarde
    # doit donc disposer des variables.
    paires = tuple(
        (code, nom)
        for code in ("CHARGE-INFRA", "CHARGE-API", "CHARGE-K8S", "CHARGE-BKP", "SUPERVISION-150")
        for nom in ("MDP_AIRFLOW", "MDP_SCHEDULER")
    )
    for app_code, nom in paires:
        valeur = variables.get(nom)
        if not valeur:
            continue
        app_id = applications.get(app_code)
        if app_id is None:
            continue
        existantes = api.get("/variables", scope="APPLICATION", scopeId=app_id)
        if any(v["name"] == nom for v in existantes):
            continue
        api.post("/variables", {
            "scope": "APPLICATION", "scopeId": app_id, "name": nom,
            "value": valeur, "secret": True,
        })
