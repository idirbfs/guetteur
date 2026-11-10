#!/usr/bin/env python3
"""Exécute le catalogue par vagues contre l'infrastructure réelle.

Chaque vague est une chaîne publicationnée en une transaction : elle reprend
des jobs déjà définis (identifiants connus) et les enchaîne par niveaux de
travaux parallèles. La production est déclenchée puis attendue ; les runs sont
contrôlés (DONE_OK / DONE_KO / SKIPPED) avant de passer à la vague suivante.

Garde-fous : nombre maximal de jobs K8S_JOB réellement créés par vague, taille
maximale d'une vague, délai d'attente maximal.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import ErreurApi, Ordonnanceur  # noqa: E402

DOSSIER_SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".sortie")
TAILLE_NIVEAU = 10


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def charger_manifeste(chemin: str) -> list[dict]:
    entrees = []
    with open(chemin, encoding="utf-8") as f:
        for ligne in f:
            ligne = ligne.strip()
            if ligne:
                entrees.append(json.loads(ligne))
    return entrees


class Selecteur:
    """Tire les jobs du catalogue vague par vague, en mélangeant les familles."""

    def __init__(self, entrees: list[dict]):
        self.entrees = entrees
        self.par_famille: dict[str, list[dict]] = defaultdict(list)
        for e in entrees:
            self.par_famille[e["famille"]].append(e)
        self.positions = {f: 0 for f in self.par_famille}
        self.familles = sorted(self.par_famille)

    def prendre(self, nombre: int, max_k8s: int) -> list[dict]:
        choisis: list[dict] = []
        k8s_pris = 0
        index = 0
        while len(choisis) < nombre and index < 100_000:
            for famille in self.familles:
                if len(choisis) >= nombre:
                    break
                lot = self.par_famille[famille]
                pos = self.positions[famille]
                if pos >= len(lot):
                    continue
                entree = lot[pos]
                self.positions[famille] = pos + 1
                if entree["type"] == "K8S_JOB":
                    if k8s_pris >= max_k8s:
                        continue
                    k8s_pris += 1
                choisis.append(entree)
            index += 1
        return choisis


def construire_conception(entrees: list[dict], prefixe: str, taille_niveau: int) -> tuple[list[dict], list[dict]]:
    """Étapes (par niveaux) et liens du graphe d'une vague.

    Les portes de niveau sont liées en `ALWAYS` : une vague de charge doit
    exécuter tous ses jobs, même si l'un d'eux échoue. La propagation
    d'échec (`ON_SUCCESS`) reste démontrée : l'étape qui suit un job attendu en
    échec est liée à celui-ci et se retrouve `SKIPPED`.
    """
    etapes: list[dict] = []
    liens: list[dict] = []
    paires: set[tuple[str, str]] = set()
    porte_precedente: str | None = None
    porte_courante: str | None = None
    for i, entree in enumerate(entrees):
        if i % taille_niveau == 0:
            # nouveau niveau : ses étapes démarrent quand la porte du niveau précédent est terminée
            porte_precedente = porte_courante
            porte_courante = f"s{i:04d}"
        ref = f"s{i:04d}"
        etapes.append({"ref": ref, "name": f"{prefixe}-{ref}", "job": {"id": entree["id"]}})
        if porte_precedente is not None:
            liens.append({"fromRef": porte_precedente, "toRef": ref, "condition": "ALWAYS"})
            paires.add((porte_precedente, ref))
        # propagation d'échec : l'étape suivante dépend du job en échec attendu
        precedent = entrees[i - 1] if i > 0 else None
        if (precedent is not None and precedent.get("attendu") == "KO"
                and i % taille_niveau != 0 and (f"s{i - 1:04d}", ref) not in paires):
            liens.append({"fromRef": f"s{i - 1:04d}", "toRef": ref, "condition": "ON_SUCCESS"})
            paires.add((f"s{i - 1:04d}", ref))
    return etapes, liens


def etat_runs(api: Ordonnanceur, production_id: int) -> Counter:
    return Counter(r["status"] for r in api.runs(production_id))


def attendre_production(api: Ordonnanceur, production_id: int, delai_max: int) -> dict:
    debut = time.time()
    dernier = None
    while time.time() - debut < delai_max:
        runs = api.runs(production_id)
        compte = Counter(r["status"] for r in runs)
        if compte != dernier:
            log(f"  production {production_id} : {dict(compte)}")
            dernier = compte
        actifs = sum(compte[s] for s in ("WAITING", "PENDING", "RUNNING", "HELD"))
        if runs and actifs == 0:
            return compte
        time.sleep(10)
    return dernier or Counter()


def main() -> int:
    parseur = argparse.ArgumentParser(description="Exécution du catalogue par vagues")
    parseur.add_argument("--vagues", type=int, default=5, help="nombre de vagues à exécuter")
    parseur.add_argument("--taille", type=int, default=500, help="jobs par vague")
    parseur.add_argument("--max-k8s", type=int, default=200, help="jobs K8S_JOB maximum par vague")
    parseur.add_argument("--delai-max", type=int, default=1800, help="attente maximale d'une vague (s)")
    parseur.add_argument("--niveau", type=int, default=200, help="jobs exécutés en parallèle par niveau")
    parseur.add_argument("--manifeste", default=os.path.join(DOSSIER_SORTIE, "manifeste-catalogue.jsonl"))
    parseur.add_argument("--application", default="CHARGE-INFRA")
    parseur.add_argument("--sortie", default=DOSSIER_SORTIE, help="dossier du bilan")
    args = parseur.parse_args()

    entrees = charger_manifeste(args.manifeste)
    log(f"catalogue : {len(entrees)} jobs")
    selecteur = Selecteur(entrees)

    api = Ordonnanceur()
    applications = api.applications()
    if args.application not in applications:
        log(f"application {args.application} absente")
        return 1
    app_id = applications[args.application]

    bilan_global: list[dict] = []
    for numero in range(1, args.vagues + 1):
        nom = f"CHARGE-VAGUE-{numero:03d}"
        choisis = selecteur.prendre(args.taille, args.max_k8s)
        if not choisis:
            log("catalogue épuisé")
            break
        par_type = Counter(c["type"] for c in choisis)
        log(f"vague {numero} : {len(choisis)} jobs {dict(par_type)}")

        chaine = api.creer_chaine(app_id, nom, f"Vague de charge n° {numero} ({len(choisis)} jobs)")
        etapes, liens = construire_conception(choisis, nom, args.niveau)
        try:
            api.publier_conception(chaine["id"], {
                "version": chaine.get("version") or 0,
                "comment": f"Vague de charge {numero}",
                "steps": etapes,
                "dependencies": liens,
            })
        except ErreurApi as exc:
            log(f"publication de la vague {numero} refusée : {exc}")
            bilan_global.append({"vague": numero, "erreur": str(exc)})
            continue
        log(f"  chaîne {chaine['id']} publiée ({len(etapes)} étapes, {len(liens)} liens)")

        declencheur = api.creer_declencheur(chaine["id"], "MANUAL")
        production = api.declencher(declencheur["id"])
        production_id = production["id"] if isinstance(production, dict) else None
        log(f"  production {production_id} déclenchée")

        compte = attendre_production(api, production_id, args.delai_max)
        log(f"  vague {numero} terminée : {dict(compte)}")

        # Détail des échecs (premiers cas) pour diagnostic
        echecs = []
        for r in api.runs(production_id):
            if r["status"] in ("DONE_KO", "ABORTED", "SKIPPED"):
                echecs.append({
                    "job": r.get("job", {}).get("name"),
                    "statut": r["status"],
                    "exit": r.get("exitCode"),
                    "details": (r.get("details") or "")[:300],
                })
        bilan_global.append({"vague": numero, "production": production_id, "compte": dict(compte),
                             "echecs": echecs[:20], "nb_echecs": len(echecs)})
        if echecs:
            log(f"  {len(echecs)} runs en échec — premiers : "
                + "; ".join(f"{e['job']} ({e['statut']}, exit={e['exit']})" for e in echecs[:3]))

    os.makedirs(args.sortie, exist_ok=True)
    rapport = os.path.join(args.sortie, "bilan-vagues.json")
    with open(rapport, "w", encoding="utf-8") as f:
        json.dump(bilan_global, f, ensure_ascii=False, indent=2)
    log(f"bilan : {rapport}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
