#!/usr/bin/env python3
"""Crée et publie la chaîne « Supervision » de 150 étapes, puis la lance.

Les 150 étapes sont publiées en une seule transaction
(`PUT /api/v1/chains/{id}/design`) : le graphe est donc atomique et versionné.
Le DAG est réel : 15 niveaux de contrôles parallèles, des branches de
diagnostic en `ON_FAILURE`, des étapes de contrôle en `ALWAYS`, et des jobs
qui interrogent réellement l'infrastructure (Proxmox, VMs, PostgreSQL,
Prometheus, Loki, MinIO, cluster Kubernetes).
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import ErreurApi, Ordonnanceur  # noqa: E402
from catalogue import (CasTest, cas_http, cas_k8s, cas_shell, charger_inventaire)  # noqa: E402
from preparation import assurer_applications, assurer_variables  # noqa: E402

TAILLE_NIVEAU = 10


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def _cas_par_cle(cas: list[CasTest]) -> dict[str, CasTest]:
    return {c.cle: c for c in cas}


def construire_etapes(inv: dict) -> tuple[list[dict], list[dict]]:
    """Retourne (étapes, liens) du graphe à 150 étapes."""
    shell = _cas_par_cle(cas_shell(inv))
    http = _cas_par_cle(cas_http(inv))
    k8s = _cas_par_cle(cas_k8s(inv))

    # Une entrée de plan : niveau, nom d'étape, cas de test, condition d'attache,
    # et éventuellement la référence d'étape dont elle dépend explicitement
    # (None = la « porte » du niveau précédent).
    plan: list[dict] = []

    def ajoute(niveau: int, nom: str, cas: CasTest, condition: str = "ON_SUCCESS", source: str | None = None) -> None:
        plan.append({"niveau": niveau, "nom": nom, "cas": cas, "condition": condition, "source": source})

    # ---- Niveau 0 : les prérequis de la supervision ----
    niveau0 = [
        ("Sonde API Kubernetes", shell.get("tcp-k8s-node-6443")),
        ("Sonde ingress HTTP", shell.get("tcp-ingress-80")),
        ("Résolution DNS interne", shell.get("dns-app-app0000-svc-cluster-local")),
        ("Port PostgreSQL de la VM", shell.get("tcp-postgres-vm-5432")),
        ("API Proxmox minipc1", shell.get("proxmox-minipc1")),
        ("API Proxmox laptop", shell.get("proxmox-laptop")),
        ("API Proxmox dell", shell.get("proxmox-dell")),
        ("Santé Prometheus", http.get("http-prometheus")),
        ("Santé Gitea", http.get("http-gitea")),
        ("Base de l'ordonnanceur", shell.get("postgres-vm-22")),
    ]
    for nom, cas in niveau0:
        if cas is not None:
            ajoute(0, nom, cas)
    # Références du niveau 0 (elles servent de source aux branches ON_FAILURE)
    ref_niveau0 = [f"e{i:03d}" for i in range(len(plan))]

    # ---- Niveaux 1 à 13 : la supervision réelle ----
    ajoute(1, "Charge CPU minipc1", shell["metrics-minipc1"])
    ajoute(1, "Charge CPU laptop", shell["metrics-laptop"])
    ajoute(1, "Charge CPU dell", shell["metrics-dell"])
    ajoute(1, "Charge CPU postgres-vm", shell["metrics-postgres-vm"])
    ajoute(1, "Charge CPU k8s-node", shell["metrics-k8s-node"])
    ajoute(1, "Charge CPU k8s-worker", shell["metrics-k8s-worker"])
    ajoute(1, "Charge CPU k8s-worker2", shell["metrics-k8s-worker2"])
    ajoute(1, "Espace disque du pod", shell["autodiag-df"])
    ajoute(1, "Mémoire du pod", shell["autodiag-mem"])
    ajoute(1, "Charge du pod", shell["autodiag-charge"])

    for svc in inv["services_http"][10:20]:
        ajoute(2, f"Contrôle HTTP {svc['nom']}", http[f"http-{svc['nom']}"])

    ajoute(3, "Backup PostgreSQL airflow", k8s["dump-airflow"])
    ajoute(3, "Backup PostgreSQL scheduler", k8s["dump-scheduler"])
    ajoute(3, "Tables de la base airflow", k8s["sql-00"])
    ajoute(3, "Taille de la base airflow", k8s["sql-01"])
    ajoute(3, "Connexions actives airflow", k8s["sql-02"])
    ajoute(3, "Dernier démarrage de backend", k8s["sql-03"])
    ajoute(3, "Sonde du port PostgreSQL", shell["tcp-postgres-vm-5432"])
    ajoute(3, "Port SSH de la VM Postgres", shell["tcp-postgres-vm-22"])
    ajoute(3, "Métriques de la VM Postgres", shell["metrics-postgres-vm"])
    ajoute(3, "Réponse de l'API Proxmox (minipc1)", shell["proxmox-minipc1"])

    sondes = [c for c in k8s.values() if c.famille == "probe-k8s"]
    for i, cas in enumerate(sorted(sondes, key=lambda c: c.cle)[:10]):
        ajoute(4, f"Sonde réseau pod {i:02d}", cas)

    for i, requete in enumerate(inv["requetes_prometheus"][:10]):
        ajoute(5, f"PromQL {i:02d}", http[f"prom-{i:02d}"])

    for svc in inv["services_http"][20:30]:
        ajoute(6, f"Contrôle HTTP {svc['nom']}", http[f"http-{svc['nom']}"])

    for nom in inv["noms_dns"][:10]:
        ajoute(7, f"Résolution DNS {nom}", shell[f"dns-{nom.replace('.', '-')}"])

    for cas in sorted((c for c in k8s.values() if c.famille == "metriques-k8s"), key=lambda c: c.cle):
        ajoute(8, f"Mémoire vue du pod ({cas.cle})", cas)

    # ---- Niveau 9 : contrôles systématiques (ALWAYS) et diagnostics (ON_FAILURE) ----
    # ALWAYS : contrôle systématique, exécuté même si le niveau précédent a échoué.
    # Ils sont ajoutés EN PREMIER : la porte du niveau 9 doit toujours s'exécuter,
    # sinon les niveaux suivants (dépendants de cette porte) seraient sautés.
    toujours = [
        ("Toujours : espace disque", shell["autodiag-df"]),
        ("Toujours : mémoire", shell["autodiag-mem"]),
        ("Toujours : DNS interne", shell["dns-app-app0000-svc-cluster-local"]),
        ("Toujours : API Proxmox", shell["proxmox-dell"]),
        ("Toujours : métriques", shell["metrics-dell"]),
    ]
    for nom, cas in toujours:
        ajoute(9, nom, cas, "ALWAYS")

    # ON_FAILURE : un diagnostic ne s'exécute que si le contrôle correspondant a échoué.
    paires_ko = [
        ("Diagnostic API Kubernetes", shell["tcp-k8s-node-6443"], ref_niveau0[0]),
        ("Diagnostic PostgreSQL", shell["tcp-postgres-vm-5432"], ref_niveau0[3]),
        ("Diagnostic Proxmox minipc1", shell["proxmox-minipc1"], ref_niveau0[4]),
        ("Diagnostic ingress", shell["tcp-ingress-80"], ref_niveau0[1]),
        ("Diagnostic Prometheus", http["http-prometheus"], ref_niveau0[7]),
    ]
    for nom, cas, source in paires_ko:
        ajoute(9, nom, cas, "ON_FAILURE", source)

    # ---- Niveaux 10 à 13 : contrôles rapprochés ----
    for i, cas in enumerate(sorted(sondes, key=lambda c: c.cle)[10:20]):
        ajoute(10, f"Sonde réseau pod {i:02d}", cas)

    for i, requete in enumerate(inv["requetes_prometheus"][:10]):
        ajoute(11, f"PromQLBis {i:02d}", http[f"prom-{i:02d}"])

    for svc in inv["services_http"][:10]:
        ajoute(12, f"Contrôle HTTP {svc['nom']}", http[f"http-{svc['nom']}"])

    for cas in sorted((c for c in shell.values() if c.famille == "tcp"), key=lambda c: c.cle)[:10]:
        ajoute(13, f"Port {cas.cle}", cas)

    # ---- Complétion : 150 étapes, réparties en 14 niveaux de 10 ----
    while len(plan) < 150:
        restants = sorted((c for c in shell.values() if c.famille == "tcp"), key=lambda c: c.cle)
        cas = restants[len(plan) % len(restants)]
        ajoute(14, f"Contrôle port {len(plan):03d}", cas)
    plan = plan[:150]

    etapes: list[dict] = []
    liens: list[dict] = []
    refs_par_niveau: dict[int, list[str]] = {}
    noms_vus: set[str] = set()

    for index, entree in enumerate(plan):
        ref = f"e{index:03d}"
        nom_unique = f"{index:03d}-{entree['nom']}"
        while nom_unique.lower() in noms_vus:
            nom_unique += "x"
        noms_vus.add(nom_unique.lower())
        cas = entree["cas"]
        etapes.append({
            "ref": ref,
            "name": nom_unique,
            "job": {"fields": {
                "name": f"sup150-{ref}-{cas.cle}",
                "description": cas.description,
                "type": cas.type,
                "taskPayload": cas.payload,
                "timeoutSeconds": cas.timeout,
                "retryCount": cas.retry,
                "retryDelaySeconds": 30,
                "enabled": True,
            }},
        })
        refs_par_niveau.setdefault(entree["niveau"], []).append(ref)

    # Liens : chaque niveau dépend de la « porte » du niveau précédent, sauf
    # les branches qui pointent explicitement un autre contrôle (ON_FAILURE).
    niveaux = sorted(refs_par_niveau)
    for i, niveau in enumerate(niveaux):
        porte_precedente = refs_par_niveau[niveaux[i - 1]][0] if i > 0 else None
        for index, entree in enumerate(plan):
            if entree["niveau"] != niveau:
                continue
            ref = f"e{index:03d}"
            if porte_precedente is None:
                continue  # niveau 0 : aucune dépendance, tout démarre en parallèle
            source = entree["source"] or porte_precedente
            liens.append({"fromRef": source, "toRef": ref, "condition": entree["condition"]})

    return etapes, liens


def main() -> int:
    parseur = argparse.ArgumentParser(description="Création du graphe Supervision de 150 étapes")
    parseur.add_argument("--nom", default="Supervision — 150 étapes")
    parseur.add_argument("--application", default="SUPERVISION-150")
    parseur.add_argument("--reprendre", action="store_true", help="réutilise la chaîne existante")
    parseur.add_argument("--sans-publier", action="store_true",
                         help="ne republie pas la conception (chaîne déjà publiée)")
    parseur.add_argument("--lancer", action="store_true", help="déclenche la production à la publication")
    args = parseur.parse_args()

    inv = charger_inventaire()
    api = Ordonnanceur()
    applications = assurer_applications(api, inv)
    # Les jobs de sauvegarde ont besoin des mots de passe (variables secrètes).
    assurer_variables(api, applications)
    if args.application not in applications:
        log(f"application {args.application} absente : créer le catalogue d'abord")
        return 1
    app_id = applications[args.application]

    chaine = None
    if args.reprendre:
        for c in api.chains():
            if c["name"] == args.nom:
                chaine = c
                log(f"chaîne existante réutilisée : id {c['id']} (version {c.get('version')})")
                break

    if chaine is None:
        chaine = api.creer_chaine(app_id, args.nom, "Graphe de supervision : 150 contrôles réels de l'infrastructure")
        log(f"chaîne créée : id {chaine['id']}")

    etapes, liens = construire_etapes(inv)
    log(f"{len(etapes)} étapes, {len(liens)} liens")

    if args.sans_publier:
        log("publication ignorée (--sans-publier)")
    else:
        version = chaine.get("version") or 0
        corps = {"version": version, "comment": "Graphe de supervision 150 étapes",
                 "steps": etapes, "dependencies": liens}
        try:
            resultat = api.publier_conception(chaine["id"], corps)
        except ErreurApi as exc:
            log(f"publication refusée : {exc}")
            return 2
        log(f"publication OK : version {resultat['version']}, {len(resultat['steps'])} étapes")

    if args.lancer:
        declencheur = api.creer_declencheur(chaine["id"], "MANUAL")
        log(f"déclencheur manuel créé : id {declencheur['id']}")
        production = api.declencher(declencheur["id"])
        log(f"production déclenchée : {production.get('id') if isinstance(production, dict) else production}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
