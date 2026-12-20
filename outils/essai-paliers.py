#!/usr/bin/env python3
"""Cherche la limite de Guetteur sur le cluster en montant la charge par paliers.

Chaque palier dépose sur le NFS un fichier `charge-dummy.cfg` (scripts/charge-dummy.py : des hôtes et des services `check_dummy`, aucune cible réelle),
attend que les trois Guetteur l'aient rechargé, laisse passer le premier tour, puis mesure deux minutes de régime établi.
Un palier est RÉUSSI si le débit atteint 95 % de la cible, le retard de lancement p99 reste sous 1 s, aucun créneau n'est sauté, aucun pod ne
redémarre ni ne sort du service. Le premier palier qui échoue est la limite ; la charge est alors retirée.

Une surveillance des nœuds tourne pendant tout l'essai (WSL, master, worker-2) et retire la charge AVANT que la machine ne fige : charge de WSL au-delà
de 12 ou moins de 3 Go de mémoire disponible, master au-delà de 20 de charge, de 90 % de CPU occupé ou sous 2,5 Go, un nœud qui n'est plus Ready, Prometheus au-delà de 4,8 Go (limite 5 Go), ou un redémarrage de pod hors de Guetteur (relevé en fin de palier). worker-2 est relevé pour information.

Usage : outils/essai-paliers.py [--paliers 60000,80000,100000] [--sortie rapport.json]
Prérequis : KUBECONFIG, accès SSH à laptop (NFS), master et worker-2, Prometheus du cluster (port-forward lancé ici).
"""
import argparse
import json
import pathlib
import subprocess
import sys
import time
import urllib.parse
import urllib.request

NFS = "/mnt/backups/guetteur-config/homelab/charge-dummy.cfg"
BASE = 4000  # contrôles par minute de la supervision réelle (hôtes et services d'origine, clones TCP/HTTP)
PROM = "http://127.0.0.1:19091"
SEUIL_WSL_CHARGE = 12   # 16 cœurs partagés avec l'environnement de développement
SEUIL_MASTER_CHARGE = 20  # 14 cœurs, plan de contrôle. La charge compte aussi les processus bloqués sur le NFS (journal) : 14,2 mesuré avec 70 % de CPU seulement
SEUIL_PROMETHEUS_MO = 4800  # mémoire de Prometheus (limite 5 Gi = 5120 Mo ; 4,4 Go au repos le 2026-12-20) : tué (OOMKilled) à 4,1 millions de séries
SEUIL_CPU = 90  # % de CPU occupé sur master, mesuré sur une seconde : la vraie saturation
DEPOT = pathlib.Path(__file__).resolve().parent.parent


def sh(cmd, timeout=60):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout).stdout.strip()


def prom(expr):
    url = PROM + "/api/v1/query?" + urllib.parse.urlencode({"query": expr})
    try:
        return json.load(urllib.request.urlopen(url, timeout=40))["data"]["result"]
    except Exception:
        return []


def valeur(expr, defaut=0.0):
    r = prom(expr)
    return float(r[0]["value"][1]) if r else defaut


def par_pod(expr):
    return {x["metric"].get("pod", "?"): float(x["value"][1]) for x in prom(expr)}


class Seuil(Exception):
    pass




def cpu_occupe(sortie):
    """Pourcentage de CPU occupé entre deux lectures de /proc/stat (lignes « cpu ... » séparées par une seconde)."""
    lignes = [list(map(int, l.split()[1:])) for l in sortie.splitlines() if l.startswith("cpu ")]
    if len(lignes) != 2:
        return 0.0
    a, b = lignes
    total = sum(b) - sum(a)
    repos = (b[3] + b[4]) - (a[3] + a[4])
    return round(100 * (total - repos) / total, 1) if total else 0.0


def noeud(h):
    sortie = sh(f"ssh -o ConnectTimeout=6 {h} 'echo $(cut -d\" \" -f1 /proc/loadavg) $(free -m | awk \"NR==2{{print \\$7}}\"); head -1 /proc/stat; sleep 1; head -1 /proc/stat'", 30)
    try:
        c, m = sortie.splitlines()[0].split()
        return float(c), int(m), cpu_occupe(sortie)
    except ValueError:
        return None


def restarts_hors_guetteur():
    """Redémarrages cumulés de tous les pods des autres espaces de noms : une charge qui gêne le cluster en fait redémarrer."""
    sortie = sh("kubectl get pods -A --no-headers | grep -v '^guetteur ' | awk '{print $5}' | sed 's/ .*//' | paste -sd+ | bc", 60)
    try:
        return int(sortie)
    except ValueError:
        return 0


def noeuds_prets():
    """Faux seulement si l'API répond et qu'un nœud n'est pas Ready : une API qui ne répond pas à un instant donné (coupure brève) ne suffit pas à arrêter l'essai."""
    for _ in range(4):
        sortie = sh("kubectl --request-timeout=15s get nodes --no-headers 2>/dev/null | awk '{print $2}'", 40)
        if sortie:
            return all(e == "Ready" for e in sortie.split())
        time.sleep(5)
    return True


def surveiller():
    """Un relevé des nœuds qui portent Guetteur (WSL, master) et de worker-2 (information) ; lève Seuil si la machine est en danger."""
    wsl_c = float(open("/proc/loadavg").read().split()[0])
    wsl_m = int(sh("free -m | awk 'NR==2{print $7}'") or 0)
    master = noeud("master")
    w2 = noeud("worker-2")
    releve = {"wsl": (wsl_c, wsl_m), "master": master, "worker-2": w2}
    if wsl_c > SEUIL_WSL_CHARGE or wsl_m < 3000:
        raise Seuil(f"WSL : charge {wsl_c}, {wsl_m} Mo disponibles")
    if master is None:
        raise Seuil("master injoignable")
    if master[0] > SEUIL_MASTER_CHARGE or master[1] < 2500 or master[2] > SEUIL_CPU:
        raise Seuil(f"master : charge {master[0]}, {master[1]} Mo, CPU {master[2]} %")
    if not noeuds_prets():
        raise Seuil("un nœud n'est plus Ready")
    prometheus = valeur('container_memory_working_set_bytes{namespace="monitoring",pod=~"prometheus-.*",container="prometheus"}/1048576')
    if prometheus > SEUIL_PROMETHEUS_MO:
        raise Seuil(f"Prometheus : {prometheus:.0f} Mo")
    return releve


def attendre(duree, releves):
    fin = time.time() + duree
    while time.time() < fin:
        releves.append(surveiller())
        time.sleep(15)


def retirer_charge():
    sh(f"ssh laptop 'rm -f {NFS}'")


def pods_sains():
    sortie = sh("kubectl -n guetteur get pods --no-headers | grep '^guetteur-'")
    lignes = sortie.splitlines()
    pret = all(l.split()[1] == "2/2" for l in lignes) and len(lignes) >= 3
    redemarrages = sum(int(l.split()[3].split()[0]) for l in lignes)
    return pret, redemarrages


def palier(cible, restarts0, objets_reels, hors0):
    hotes = round((cible - BASE) / 10)
    fichier = pathlib.Path("/tmp") / "charge-dummy-palier.cfg"
    sh(f"{DEPOT}/scripts/charge-dummy.py --hotes {hotes} --services-par-hote 9 --sortie {fichier}")
    sh(f"scp -q {fichier} laptop:{NFS} && ssh laptop 'chmod 644 {NFS}'")
    releves = []
    debut = time.time()
    # 1. rechargement : le fichier REMPLACE la charge du palier précédent ; objets = réels + hôtes * 10
    cible_objets = objets_reels + hotes * 10
    while time.time() - debut < 300:
        releves.append(surveiller())
        o = valeur("sum(guetteur_objets)")
        if o >= cible_objets * 0.98:
            break
        time.sleep(15)
    t_recharge = round(time.time() - debut)
    # 2. premier tour puis régime établi
    attendre(180, releves)
    mesure0 = len(releves)
    attendre(120, releves)
    regime = releves[mesure0:]
    pret, redemarrages = pods_sains()
    m = {
        "cible": cible,
        "hotes_ajoutes": hotes,
        "objets": valeur("sum(guetteur_objets)"),
        "rechargement_s": t_recharge,
        "controles_par_minute": round(60 * valeur("sum(rate(guetteur_controles_executes_total[2m]))")),
        "retard_p99_max_s": max(par_pod('guetteur_retard_lancement_secondes{quantile="0.99"}').values() or [0]),
        "creneaux_sautes_par_s": valeur("sum(rate(guetteur_creneaux_sautes_total[2m]))"),
        "sans_reponse_par_s": valeur("sum(rate(guetteur_controles_sans_reponse_total[2m]))"),
        "cpu_pod": {k: round(v, 2) for k, v in par_pod('sum by (pod)(rate(container_cpu_usage_seconds_total{namespace="guetteur",container="guetteur"}[2m]))').items()},
        "memoire_pod_mo": {k: round(v) for k, v in par_pod('container_memory_working_set_bytes{namespace="guetteur",container="guetteur"}/1048576').items()},
        "postgresql_cpu": round(valeur('sum(rate(container_cpu_usage_seconds_total{namespace="guetteur",pod=~"postgresql-.*"}[2m]))'), 2),
        "redis_cpu": round(valeur('sum(rate(container_cpu_usage_seconds_total{namespace="guetteur",pod=~"redis-ha-.*",container="redis"}[2m]))'), 2),
        "prometheus_series": round(valeur("prometheus_tsdb_head_series")),
        "pods_prets": pret,
        "redemarrages": redemarrages - restarts0,
        "noeuds_pic": {
            "wsl_charge": max(r["wsl"][0] for r in regime),
            "wsl_dispo_mo_min": min(r["wsl"][1] for r in regime),
            "master_charge": max(r["master"][0] for r in regime if r["master"]),
            "master_dispo_mo_min": min(r["master"][1] for r in regime if r["master"]),
            "master_cpu_pct": max(r["master"][2] for r in regime if r["master"]),
            "worker2_charge_info": max((r["worker-2"][0] for r in regime if r["worker-2"]), default=None),
        },
    }
    raisons = []
    if m["controles_par_minute"] < 0.95 * cible:
        raisons.append(f"débit {m['controles_par_minute']} < 95 % de {cible}")
    if m["retard_p99_max_s"] > 1:
        raisons.append(f"retard p99 {m['retard_p99_max_s']} s")
    if m["creneaux_sautes_par_s"] > 0:
        raisons.append(f"créneaux sautés {m['creneaux_sautes_par_s']:.2f}/s")
    if not pret:
        raisons.append("un pod n'est pas prêt")
    m["redemarrages_hors_guetteur"] = restarts_hors_guetteur() - hors0
    if m["redemarrages_hors_guetteur"] > 0:
        raisons.append(f"{m['redemarrages_hors_guetteur']} redémarrage(s) hors Guetteur")
    if m["redemarrages"] > 0:
        raisons.append(f"{m['redemarrages']} redémarrage(s)")
    m["verdict"] = "REUSSI" if not raisons else "LIMITE"
    m["raisons"] = raisons
    return m


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("--paliers", default="80000,100000,125000,150000,175000,200000")
    a.add_argument("--sortie", default="essai-paliers.json")
    a.add_argument("--garder", action="store_true", help="laisse la charge du dernier palier réussi en place (essais de panne ou de mise à jour sous charge) ; sinon elle est retirée")
    a = a.parse_args()
    pf = subprocess.Popen("kubectl -n monitoring port-forward svc/monitoring-kube-prometheus-prometheus 19091:9090",
                          shell=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(5)
    resultats = []
    try:
        pret, restarts0 = pods_sains()
        if not pret:
            sys.exit("les trois Guetteur ne sont pas prêts")
        retirer_charge()
        time.sleep(100)  # le temps que la charge éventuelle soit retirée de la configuration active
        objets_reels = valeur("sum(guetteur_objets)")
        hors0 = restarts_hors_guetteur()
        print(f"objets réels : {objets_reels:.0f}", flush=True)
        for cible in [int(x) for x in a.paliers.split(",")]:
            print(f"== palier {cible} par minute", flush=True)
            try:
                m = palier(cible, restarts0, objets_reels, hors0)
            except Seuil as s:
                m = {"cible": cible, "verdict": "ARRET", "raisons": [f"surveillance des nœuds : {s}"]}
            resultats.append(m)
            print(json.dumps(m, ensure_ascii=False), flush=True)
            pathlib.Path(a.sortie).write_text(json.dumps(resultats, indent=1, ensure_ascii=False))
            if m["verdict"] != "REUSSI":
                break
    finally:
        if a.garder and resultats and resultats[-1]["verdict"] == "REUSSI":
            print("charge gardée (--garder) : la retirer avec « ssh laptop rm -f %s »" % NFS, flush=True)
        else:
            retirer_charge()
            print("charge retirée", flush=True)
        pf.terminate()


if __name__ == "__main__":
    main()
