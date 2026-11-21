#!/usr/bin/env python3
"""Jeu de données de charge en jobs SIMULE (ticket #129).

Crée par l'API un gros référentiel qui charge le MOTEUR sans exécuter de vrais jobs : environnements, applications
(chaînes), DAG de jobs ``SIMULE`` (séquences, éventails, portes ET), déclencheurs CYCLIC/CRON, liens entre
applications et sous-chaînes. Le serveur doit avoir ``SCHEDULER_SIMULATION_ENABLED=true`` (jamais en production).

Tout passe par l'API REST (mêmes contrôles, même audit, mêmes verrous que l'UI) : chaque application est publiée
par une proposition puis ``PUT /chains/{id}/design?proposalId=`` (fonctionne que la proposition soit obligatoire ou
non). Le plan est **déterministe** (``--graine``) et la génération **reprenable** : une application déjà publiée
(version > 0) est laissée telle quelle. Tous les objets portent le préfixe ``--prefixe`` (``CHARGE``) ; ``nettoyer``
les supprime.

Exemples ::

    python3 seed_simule.py generer --environnements 20 --applications 200 --jobs 50
    python3 seed_simule.py generer --petit --simuler          # plan seulement, aucune écriture
    python3 seed_simule.py nettoyer --interrompre             # arrête les productions puis supprime tout
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import random
import sys
import time
from dataclasses import dataclass, field

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from api import ErreurApi, Ordonnanceur  # noqa: E402

DOSSIER_SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".sortie")


def log(message: str) -> None:
    print(time.strftime("%H:%M:%S ") + message, flush=True)


# ---------------------------------------------------------------------------------------------------------------------
# Plan (pur, déterministe)
# ---------------------------------------------------------------------------------------------------------------------

@dataclass
class PlanApplication:
    environnement: str
    nom: str
    role: str  # "racine" (déclencheur), "dependante" (lien entrant, sans déclencheur), "fille" (cible de sous-chaîne)
    etapes: list[dict] = field(default_factory=list)
    liens: list[dict] = field(default_factory=list)
    declencheur: dict | None = None
    lien_depuis: str | None = None  # nom de l'application source du lien d'application
    condition_lien: str = "ON_SUCCESS"
    sous_chaine: str | None = None  # nom de l'application fille appelée en dernière étape


@dataclass
class Reglages:
    prefixe: str = "CHARGE"
    environnements: int = 2
    applications: int = 10
    jobs: int = 20
    largeur_max: int = 8
    duree_ms: int = 30_000
    jitter_ms: int = 10_000
    taux_echec: float = 0.02
    retries: int = 1
    part_thread: float = 0.0
    part_portes: float = 0.3
    part_dependantes: float = 0.2
    part_filles: float = 0.1
    part_cron: float = 0.2
    cycle_min: int = 60
    cycle_max: int = 600
    graine: int = 1


def code_environnement(r: Reglages, i: int) -> str:
    return f"{r.prefixe}-E{i:03d}"


def payload_simule(r: Reglages, alea: random.Random) -> str:
    corps = {"dureeMs": r.duree_ms, "jitterMs": r.jitter_ms, "tauxEchec": r.taux_echec}
    if r.part_thread > 0 and alea.random() < r.part_thread:
        corps["mode"] = "thread"
    return json.dumps(corps, separators=(",", ":"))


def job_simule(nom: str, r: Reglages, alea: random.Random) -> dict:
    return {"fields": {
        "name": nom,
        "description": "job simulé (charge)",
        "type": "SIMULE",
        "taskPayload": payload_simule(r, alea),
        "timeoutSeconds": max(60, (r.duree_ms + r.jitter_ms) // 1000 * 3),
        "retryCount": r.retries,
        "retryDelaySeconds": 5,
        "enabled": True,
    }}


def dag(r: Reglages, alea: random.Random, avec_sous_chaine: bool) -> tuple[list[dict], list[dict]]:
    """DAG en couches : chaque étape d'une couche dépend de 1 ou 2 étapes de la couche précédente ; une couche large
    peut être refermée par une porte ET (fan-in) avant la suivante."""
    etapes: list[dict] = []
    liens: list[dict] = []
    restant = r.jobs - (1 if avec_sous_chaine else 0)
    precedente: list[str] = []
    n = 0
    while restant > 0:
        largeur = min(restant, alea.randint(1, r.largeur_max))
        couche = []
        for _ in range(largeur):
            ref = f"j{n:04d}"
            etapes.append({"ref": ref, "name": ref, "job": job_simule(ref, r, alea)})
            for source in alea.sample(precedente, min(len(precedente), alea.randint(1, 2))):
                condition = "ALWAYS" if alea.random() < 0.1 else "ON_SUCCESS"
                liens.append({"fromRef": source, "toRef": ref, "condition": condition})
            couche.append(ref)
            n += 1
            restant -= 1
        if len(couche) >= 2 and alea.random() < r.part_portes:
            porte = f"p{n:04d}"
            etapes.append({"ref": porte, "name": porte, "job": {"fields": {
                "name": porte, "type": "GATE", "taskPayload": json.dumps({"operateur": "ET"}), "enabled": True}}})
            for source in couche:
                liens.append({"fromRef": source, "toRef": porte, "condition": "ALWAYS"})
            couche = [porte]
        precedente = couche
    if avec_sous_chaine:
        ref = "sous-chaine"
        etapes.append({"ref": ref, "name": ref, "job": None})  # job SUB_CHAIN complété quand la fille a son id
        for source in precedente:
            liens.append({"fromRef": source, "toRef": ref, "condition": "ON_SUCCESS"})
    return etapes, liens


def planifier(r: Reglages) -> list[PlanApplication]:
    alea = random.Random(r.graine)
    plans: list[PlanApplication] = []
    for e in range(r.environnements):
        env = code_environnement(r, e)
        apps: list[PlanApplication] = []
        filles: list[str] = []
        for a in range(r.applications):
            nom = f"{r.prefixe.lower()}-a{a:04d}"
            tirage = alea.random()
            if a > 0 and tirage < r.part_filles:
                role = "fille"
            elif a > 0 and tirage < r.part_filles + r.part_dependantes and apps[-1].role != "fille":
                role = "dependante"
            else:
                role = "racine"
            plan = PlanApplication(environnement=env, nom=nom, role=role)
            if role == "fille":
                filles.append(nom)
            if role == "dependante":
                plan.lien_depuis = apps[-1].nom  # toujours d'un indice plus petit : aucun cycle
                plan.condition_lien = "ALWAYS" if alea.random() < 0.3 else "ON_SUCCESS"
            if role == "racine":
                if alea.random() < r.part_cron:
                    plan.declencheur = {"scheduleType": "CRON", "cronExpression": f"0 {alea.randint(0, 59)} * * * *"}
                else:
                    plan.declencheur = {"scheduleType": "CYCLIC", "cycleSeconds": alea.randint(r.cycle_min, r.cycle_max)}
            # une racine ou une dépendante peut appeler une fille déjà planifiée (fille sans sous-chaîne : profondeur 1)
            if role != "fille" and filles and alea.random() < 0.5:
                plan.sous_chaine = alea.choice(filles)
            plan.etapes, plan.liens = dag(r, alea, plan.sous_chaine is not None)
            apps.append(plan)
        plans.extend(apps)
    return plans


# ---------------------------------------------------------------------------------------------------------------------
# Écriture par l'API
# ---------------------------------------------------------------------------------------------------------------------

class Generateur:

    def __init__(self, api: Ordonnanceur, r: Reglages, travailleurs: int):
        self.api = api
        self.r = r
        self.travailleurs = travailleurs
        self.envs: dict[str, int] = {}
        self.chaines: dict[tuple[str, str], dict] = {}

    def environnements(self, codes: list[str]) -> None:
        existants = {e["code"]: e["id"] for e in self.api.get("/environments")}
        for code in codes:
            if code not in existants:
                existants[code] = self.api.post("/environments", {"code": code, "name": f"Charge simulée {code}"})["id"]
                log(f"environnement {code} créé")
            self.envs[code] = existants[code]

    def chaines_vides(self, plans: list[PlanApplication]) -> None:
        for code, env_id in self.envs.items():
            for c in self.api.get("/chains", environmentId=env_id):
                self.chaines[(code, c["name"])] = c
        a_creer = [p for p in plans if (p.environnement, p.nom) not in self.chaines]

        def creer(p: PlanApplication) -> None:
            c = self.api.post("/chains", {"environmentId": self.envs[p.environnement], "name": p.nom,
                                          "description": f"charge simulée ({p.role})"})
            self.chaines[(p.environnement, p.nom)] = c

        self._en_parallele(creer, a_creer, "applications créées")

    def publier(self, plans: list[PlanApplication]) -> None:
        # les filles d'abord : une sous-chaîne désigne une application qui existe (et la conception le vérifie)
        filles = [p for p in plans if p.role == "fille"]
        autres = [p for p in plans if p.role != "fille"]
        for lot, libelle in ((filles, "filles publiées"), (autres, "applications publiées")):
            a_publier = [p for p in lot if (self.chaines[(p.environnement, p.nom)].get("version") or 0) == 0]
            if len(a_publier) < len(lot):
                log(f"{len(lot) - len(a_publier)} déjà publiées (reprise), laissées telles quelles")
            self._en_parallele(self._publier_une, a_publier, libelle)

    def _publier_une(self, p: PlanApplication) -> None:
        chaine = self.chaines[(p.environnement, p.nom)]
        etapes = [dict(e) for e in p.etapes]
        if p.sous_chaine:
            fille = self.chaines[(p.environnement, p.sous_chaine)]
            for e in etapes:
                if e["ref"] == "sous-chaine":
                    e["job"] = {"fields": {"name": "sous-chaine", "type": "SUB_CHAIN",
                                           "taskPayload": json.dumps({"chainId": fille["id"]}), "enabled": True}}
        corps = {"version": chaine.get("version") or 0, "comment": "jeu de charge simulé",
                 "steps": etapes, "dependencies": p.liens}
        if p.declencheur:
            champs = {"targetId": chaine["id"], "enabled": True, "catchUpPolicy": "NONE"}
            champs.update(p.declencheur)
            corps["triggers"] = [{"fields": champs}]
        proposition = self.api.post(f"/chains/{chaine['id']}/proposals",
                                    {"baseVersion": corps["version"], "state": corps, "comment": "jeu de charge simulé"})
        resultat = self.api.requete("PUT", f"/chains/{chaine['id']}/design", corps, {"proposalId": proposition["id"]})
        chaine["version"] = resultat.get("version", 1)

    def liens_applications(self, plans: list[PlanApplication]) -> None:
        existants = {(l["fromId"], l["toId"]) for l in self.api.get("/links")}
        a_creer = []
        for p in plans:
            if p.lien_depuis:
                depuis = self.chaines[(p.environnement, p.lien_depuis)]["id"]
                vers = self.chaines[(p.environnement, p.nom)]["id"]
                if (depuis, vers) not in existants:
                    a_creer.append((depuis, vers, p.condition_lien))
        self._en_parallele(lambda l: self.api.post("/links", {"fromId": l[0], "toId": l[1], "condition": l[2]}),
                           a_creer, "liens d'application créés")

    def _en_parallele(self, tache, elements: list, libelle: str) -> None:
        if not elements:
            return
        faits, erreurs = 0, 0
        with concurrent.futures.ThreadPoolExecutor(self.travailleurs) as pool:
            futurs = {pool.submit(tache, e): e for e in elements}
            for f in concurrent.futures.as_completed(futurs):
                try:
                    f.result()
                    faits += 1
                except ErreurApi as exc:
                    erreurs += 1
                    if erreurs <= 5:
                        log(f"  erreur : {exc}")
                if (faits + erreurs) % 100 == 0:
                    log(f"  {faits + erreurs}/{len(elements)}")
        log(f"{faits} {libelle}" + (f", {erreurs} en erreur" if erreurs else ""))
        if erreurs:
            raise SystemExit(2)


def statistiques(plans: list[PlanApplication]) -> dict:
    roles: dict[str, int] = {}
    for p in plans:
        roles[p.role] = roles.get(p.role, 0) + 1
    return {
        "applications": len(plans),
        "roles": roles,
        "etapes": sum(len(p.etapes) for p in plans),
        "jobsSimules": sum(1 for p in plans for e in p.etapes if e["job"] and e["job"]["fields"]["type"] == "SIMULE"),
        "portes": sum(1 for p in plans for e in p.etapes if e["job"] and e["job"]["fields"]["type"] == "GATE"),
        "liensInternes": sum(len(p.liens) for p in plans),
        "liensApplications": sum(1 for p in plans if p.lien_depuis),
        "sousChaines": sum(1 for p in plans if p.sous_chaine),
        "cycliques": sum(1 for p in plans if p.declencheur and p.declencheur["scheduleType"] == "CYCLIC"),
        "cron": sum(1 for p in plans if p.declencheur and p.declencheur["scheduleType"] == "CRON"),
    }


def generer(args) -> int:
    r = Reglages(prefixe=args.prefixe, environnements=args.environnements, applications=args.applications,
                 jobs=args.jobs, largeur_max=args.largeur_max, duree_ms=args.duree_ms, jitter_ms=args.jitter_ms,
                 taux_echec=args.taux_echec, retries=args.retries, part_thread=args.part_thread,
                 part_portes=args.part_portes, part_dependantes=args.part_dependantes, part_filles=args.part_filles,
                 part_cron=args.part_cron, cycle_min=args.cycle_min, cycle_max=args.cycle_max, graine=args.graine)
    if args.petit:
        r.environnements, r.applications, r.jobs = 1, 6, 8
    plans = planifier(r)
    stats = statistiques(plans)
    log("plan : " + json.dumps(stats, ensure_ascii=False))
    if args.simuler:
        return 0
    os.makedirs(DOSSIER_SORTIE, exist_ok=True)
    api = Ordonnanceur()
    g = Generateur(api, r, args.travailleurs)
    debut = time.monotonic()
    g.environnements(sorted({p.environnement for p in plans}))
    g.chaines_vides(plans)
    g.publier(plans)
    g.liens_applications(plans)
    manifeste = {"reglages": r.__dict__, "statistiques": stats,
                 "applications": {f"{e}/{n}": c["id"] for (e, n), c in g.chaines.items()}}
    with open(os.path.join(DOSSIER_SORTIE, "manifeste-simule.json"), "w", encoding="utf-8") as f:
        json.dump(manifeste, f, ensure_ascii=False, indent=1)
    log(f"terminé en {time.monotonic() - debut:.0f} s ; manifeste : {DOSSIER_SORTIE}/manifeste-simule.json")
    return 0


# ---------------------------------------------------------------------------------------------------------------------
# Nettoyage
# ---------------------------------------------------------------------------------------------------------------------

def nettoyer(args) -> int:
    api = Ordonnanceur()
    envs = [e for e in api.get("/environments") if e["code"].startswith(args.prefixe + "-E")]
    if not envs:
        log("aucun environnement de charge")
        return 0
    chaines = [c for e in envs for c in api.get("/chains", environmentId=e["id"])]
    ids = {c["id"] for c in chaines}
    log(f"{len(envs)} environnements, {len(chaines)} applications")
    if args.simuler:
        return 0
    # 1. plus aucune nouvelle production : déclencheurs supprimés
    for c in chaines:
        for t in api.get("/triggers", targetId=c["id"]):
            api.delete(f"/triggers/{t['id']}")
    log("déclencheurs supprimés")
    # 2. productions en cours : interrompues sur demande, sinon attendues
    fin = time.monotonic() + args.attente
    while True:
        actives = [p for env in envs for statut in ("PENDING", "RUNNING")
                   for p in api.get("/productions", environmentId=env["id"], status=statut, page=0, size=200)["items"]]
        if not actives:
            break
        if args.interrompre:
            for p in actives:
                try:
                    api.post(f"/productions/{p['id']}/abort")
                except ErreurApi as exc:
                    log(f"  abort de la production {p['id']} : {exc}")
        if time.monotonic() > fin:
            log(f"{len(actives)} productions encore actives après {args.attente} s : relancer avec --interrompre")
            return 2
        log(f"{len(actives)} productions actives, attente…")
        time.sleep(5)
    # 3. liens, applications (historique compris), environnements
    for l in api.get("/links"):
        if l["fromId"] in ids or l["toId"] in ids:
            api.delete(f"/links/{l['id']}")
    # les parents avant les filles : une fille appelée par une sous-chaîne a des runs désignés par ses jobs
    restantes = list(chaines)
    for _ in range(5):
        suivantes = []
        for c in restantes:
            try:
                api.requete("DELETE", f"/chains/{c['id']}", None, {"historique": "supprimer"})
            except ErreurApi as exc:
                if exc.statut != 409:
                    raise
                c["refus"] = exc.corps[:300]
                suivantes.append(c)
        restantes = suivantes
        if not restantes:
            break
    if restantes:
        log(f"{len(restantes)} applications non supprimées (409), par exemple {restantes[0]['name']} : {restantes[0]['refus']}")
        return 2
    for e in envs:
        api.delete(f"/environments/{e['id']}")
    log(f"nettoyage terminé : {len(chaines)} applications, {len(envs)} environnements")
    return 0


def main() -> int:
    parseur = argparse.ArgumentParser(description="Jeu de données de charge en jobs SIMULE")
    sous = parseur.add_subparsers(dest="commande", required=True)

    g = sous.add_parser("generer", help="crée (ou complète) le jeu de données")
    g.add_argument("--prefixe", default="CHARGE", help="préfixe des codes d'environnement (majuscules)")
    g.add_argument("--environnements", type=int, default=2)
    g.add_argument("--applications", type=int, default=10, help="applications par environnement")
    g.add_argument("--jobs", type=int, default=20, help="jobs SIMULE par application (hors portes)")
    g.add_argument("--largeur-max", type=int, default=8, help="largeur maximale d'une couche du DAG")
    g.add_argument("--duree-ms", type=int, default=30_000)
    g.add_argument("--jitter-ms", type=int, default=10_000)
    g.add_argument("--taux-echec", type=float, default=0.02)
    g.add_argument("--retries", type=int, default=1)
    g.add_argument("--part-thread", type=float, default=0.0, help="part des jobs en mode thread (places d'exécution)")
    g.add_argument("--part-portes", type=float, default=0.3, help="probabilité de refermer une couche par une porte ET")
    g.add_argument("--part-dependantes", type=float, default=0.2, help="applications sans déclencheur, liées à la précédente")
    g.add_argument("--part-filles", type=float, default=0.1, help="applications cibles de sous-chaînes")
    g.add_argument("--part-cron", type=float, default=0.2, help="part des racines en CRON (sinon CYCLIC)")
    g.add_argument("--cycle-min", type=int, default=60, help="période CYCLIC minimale (s)")
    g.add_argument("--cycle-max", type=int, default=600, help="période CYCLIC maximale (s)")
    g.add_argument("--graine", type=int, default=1)
    g.add_argument("--travailleurs", type=int, default=16)
    g.add_argument("--petit", action="store_true", help="1 environnement, 6 applications, 8 jobs (essai)")
    g.add_argument("--simuler", action="store_true", help="affiche le plan sans rien écrire")
    g.set_defaults(fonction=generer)

    n = sous.add_parser("nettoyer", help="supprime tout ce que generer a créé")
    n.add_argument("--prefixe", default="CHARGE")
    n.add_argument("--interrompre", action="store_true", help="interrompt les productions en cours")
    n.add_argument("--attente", type=int, default=600, help="attente maximale des productions actives (s)")
    n.add_argument("--simuler", action="store_true", help="liste sans rien supprimer")
    n.set_defaults(fonction=nettoyer)

    args = parseur.parse_args()
    return args.fonction(args)


if __name__ == "__main__":
    sys.exit(main())
