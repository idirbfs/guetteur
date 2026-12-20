#!/usr/bin/env python3
"""Provoque une panne (ou observe une mise à jour) sous charge et mesure si la supervision s'interrompt.

Usage : outils/essai-pannes.py panne NOM [--brutal] [--sortie rapport.json]
        outils/essai-pannes.py observer SECONDES [--sortie rapport.json]     (pendant qu'on fait autre chose : mise à jour, déploiement)
        outils/essai-pannes.py analyser DEBUT FIN [--sortie rapport.json]     (relit une période passée, ex. 2026-12-20T09:27:00Z 2026-12-20T09:35:00Z)

Pannes : guetteur-suiveur, guetteur-chef (pod qui tient le verrou de répartition), redis-maitre, postgres-primaire, thruk-frontal.
La panne est la suppression du pod (« kubectl delete pod ») ; avec --brutal sans délai d'arrêt (équivalent d'un plantage). Jamais de panne de nœud.

Ce qui est mesuré, sur le journal des contrôles (controles-N-AAAA-MM-JJ.csv, une ligne par contrôle, à la seconde) :
  - contrôles par seconde, tous pods : secondes sans aucun contrôle, secondes sous 90 % du régime d'avant la panne, retour à 90 % ;
  - objets dont un contrôle a manqué : écart entre deux contrôles supérieur à deux fois son intervalle plus 30 s (« trou de supervision »).
et à côté : une sonde de Thruk chaque seconde (le frontal répond 401 sans identifiants, donc « vivant » = 200, 302 ou 401), l'état des pods toutes les
deux secondes (prêt, redémarrages), le détenteur des verrous avant et après, créneaux sautés et retard p99 relevés dans Prometheus.

Zéro downtime : aucune requête Thruk échouée, aucune seconde sans contrôle, aucun objet sans contrôle pendant plus de deux intervalles.
Prérequis : KUBECONFIG, accès SSH à laptop (journal sur le NFS), Prometheus du cluster (port-forward lancé ici).
"""
import argparse
import collections
import datetime
import json
import statistics
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request

NS = "guetteur"
PROM = "http://127.0.0.1:19095"
THRUK = "http://guetteur.homelab.local/thruk/"
EXPORT = "/mnt/backups/guetteur-export"
UP = {200, 302, 401}


def sh(cmd, timeout=90):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout).stdout.strip()


def prom(expr):
    url = PROM + "/api/v1/query?" + urllib.parse.urlencode({"query": expr})
    try:
        return json.load(urllib.request.urlopen(url, timeout=40))["data"]["result"]
    except Exception:
        return []


def iso(t):
    return datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def epoch(s):
    return datetime.datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc).timestamp()


class Sondes(threading.Thread):
    """Thruk chaque seconde, les pods toutes les deux secondes."""

    def __init__(self):
        super().__init__(daemon=True)
        self.arret = False
        self.thruk = []   # (t, code, durée)
        self.pods = []    # (t, {nom: (prêt, redémarrages, uid, phase)})

    def run(self):
        dernier_pods = 0
        while not self.arret:
            debut = time.time()
            try:
                with urllib.request.urlopen(urllib.request.Request(THRUK), timeout=3) as r:
                    code = r.status
            except urllib.error.HTTPError as e:
                code = e.code
            except Exception:
                code = 0
            self.thruk.append((debut, code, time.time() - debut))
            if debut - dernier_pods >= 2:
                dernier_pods = debut
                etat = etat_pods()
                if etat:  # un kubectl sans réponse ne vaut pas « tous les pods sont tombés »
                    self.pods.append((debut, etat))
            time.sleep(max(0, 1 - (time.time() - debut)))


def etat_pods():
    sortie = sh(f"kubectl -n {NS} get pods -o json --request-timeout=10s 2>/dev/null", 30)
    try:
        items = json.loads(sortie)["items"]
    except ValueError:
        return {}
    etat = {}
    for p in items:
        nom = p["metadata"]["name"]
        statuts = p["status"].get("containerStatuses", [])
        pret = any(c["type"] == "Ready" and c["status"] == "True" for c in p["status"].get("conditions", [])) and not p["metadata"].get("deletionTimestamp")
        etat[nom] = (pret, sum(c.get("restartCount", 0) for c in statuts), p["metadata"]["uid"], p["status"].get("phase"))
    return etat


def verrous():
    """Pod qui tient chaque verrou (répartition, configuration)."""
    return {r["metric"]["verrou"]: r["metric"]["pod"] for r in prom("guetteur_verrou_detenu == 1")}


def lire_journal(debut, fin):
    """Lignes (réplica, instant, hôte, service) du journal des contrôles entre debut et fin (secondes epoch)."""
    jour = iso(debut)[:10]
    programme = (f"cd {EXPORT}\n"
                 f"awk -F, -v a={iso(debut)} -v b={iso(fin)} '$1>=a && $1<=b {{n=FILENAME; sub(/controles-/,\"\",n); sub(/-.*/,\"\",n); print n\",\"$1\",\"$2\",\"$3}}' controles-*-{jour}.csv\n")
    sortie = subprocess.run(["ssh", "laptop", "bash", "-s"], input=programme, capture_output=True, text=True, timeout=900).stdout
    lignes = []
    for l in sortie.splitlines():
        p = l.split(",", 3)
        if len(p) == 4:
            lignes.append((p[0], epoch(p[1]), p[2], p[3]))
    return lignes


def analyser_journal(lignes, t0, fin):
    """Continuité : contrôles par seconde et objets sans contrôle."""
    par_seconde = collections.Counter(int(l[1]) for l in lignes)
    avant = [par_seconde.get(s, 0) for s in range(int(t0) - 90, int(t0) - 10)]
    regime = statistics.median(avant) if avant else 0
    secondes = range(int(t0), int(fin))
    serie = [par_seconde.get(s, 0) for s in secondes]
    nul = [s for s, n in zip(secondes, serie) if n == 0]
    bas = [s for s, n in zip(secondes, serie) if regime and n < 0.9 * regime]
    retour = None
    if regime:
        for i, s in enumerate(secondes):
            if i + 10 <= len(serie) and all(n >= 0.9 * regime for n in serie[i:i + 10]) and any(x for x in bas if x <= s):
                retour = s - t0
                break
    par_replica = collections.defaultdict(collections.Counter)
    for r, t, _, _ in lignes:
        par_replica[r][int(t)] += 1
    arret_replica = {}
    for r, c in par_replica.items():
        vide = [s for s in secondes if c.get(s, 0) == 0]
        arret_replica[r] = len(vide)
    objets = collections.defaultdict(list)
    for r, t, h, sv in lignes:
        objets[(h, sv)].append(t)
    trous = []
    for cle, ts in objets.items():
        ts.sort()
        if len(ts) < 4:
            continue
        ecarts = [b - a for a, b in zip(ts, ts[1:])]
        med = statistics.median(ecarts)
        for (a, b), e in zip(zip(ts, ts[1:]), ecarts):
            if e > 2 * med + 30 and b > t0:
                trous.append((e, cle, a))
    trous.sort(reverse=True)
    return {
        "controles_total": len(lignes),
        "regime_avant_par_s": regime,
        "min_par_s": min(serie) if serie else None,
        "secondes_sans_controle": len(nul),
        "secondes_sous_90pc": len(bas),
        "retour_a_90pc_s": retour,
        "secondes_sans_controle_par_replica": dict(sorted(arret_replica.items())),
        "objets_avec_trou": len({c for _, c, _ in trous}),
        "trou_max_s": round(trous[0][0]) if trous else 0,
        "plus_gros_trous": [{"objet": "/".join(c), "trou_s": round(e), "apres": iso(a)} for e, c, a in trous[:5]],
    }


def analyser_sondes(sondes, t0, fin):
    thruk = [(t, c, d) for t, c, d in sondes.thruk if t0 - 1 <= t <= fin]
    echecs = [(t, c) for t, c, _ in thruk if c not in UP]
    plus_long = 0
    run = 0
    for _, c, _ in thruk:
        run = 0 if c in UP else run + 1
        plus_long = max(plus_long, run)
    lat = sorted(d for _, c, d in thruk if c in UP)
    pods = {}
    noms = {n for _, e in sondes.pods for n in e}
    for n in sorted(noms):
        hors = 0.0
        precedent = None
        revenu = None
        uid0 = None
        for t, e in sondes.pods:
            if t < t0 - 3:
                if n in e:
                    uid0 = e[n][2]
                continue
            pret = n in e and e[n][0]
            if precedent is not None and not precedent[1]:
                hors += t - precedent[0]
            precedent = (t, pret)
            if revenu is None and n in e and e[n][0] and uid0 and e[n][2] != uid0:
                revenu = t - t0
        premier = next((e[n] for t, e in sondes.pods if t >= t0 - 3 and n in e), None)
        dernier = next((e[n] for t, e in reversed(sondes.pods) if n in e), None)
        pods[n] = {"hors_service_s": round(hors), "retour_pret_s": round(revenu, 1) if revenu is not None else None,
                   "redemarrages": (dernier[1] - premier[1]) if premier and dernier else None}
    return {"requetes_thruk": len(thruk), "echecs_thruk": len(echecs), "plus_longue_serie_echecs_s": plus_long,
            "latence_thruk_p99_ms": round(1000 * lat[int(0.99 * (len(lat) - 1))]) if lat else None,
            "codes_en_echec": sorted({c for _, c in echecs}), "pods": pods}


def prometheus(t0, fin):
    duree = int(fin - t0) + 30
    saut = prom(f"sum(increase(guetteur_creneaux_sautes_total[{duree}s]))")
    retard = prom(f'max(max_over_time(guetteur_retard_lancement_secondes{{quantile="0.99"}}[{duree}s]))')
    return {"creneaux_sautes": round(float(saut[0]["value"][1])) if saut else None,
            "retard_p99_max_s": round(float(retard[0]["value"][1]), 3) if retard else None}


def choisir(nom):
    v = verrous()
    chef = v.get("repartition")
    if nom == "guetteur-chef":
        return chef
    if nom == "guetteur-suiveur":
        return next(p for p in ("guetteur-2", "guetteur-1", "guetteur-3", "guetteur-0") if p != chef and p != v.get("configuration"))
    if nom == "redis-maitre":
        ip = sh(f"kubectl -n {NS} exec redis-ha-0 -c sentinelle -- redis-cli -p 26379 sentinel get-master-addr-by-name guetteur | head -1")
        if ip and not ip[0].isdigit():  # les sentinelles annoncent des noms (« redis-ha-0.redis-ha »), pas des adresses
            return ip.split(".")[0]
        sortie = sh(f"kubectl -n {NS} get pods -o wide --no-headers | awk '$6==\"{ip}\"{{print $1}}'")
        return sortie.split()[0]
    if nom == "postgres-primaire":
        j = sh(f"kubectl -n {NS} exec postgresql-0 -c postgres -- patronictl list -f json", 60)
        return next(m["Member"] for m in json.loads(j) if m["Role"] in ("Leader", "Primary"))
    if nom == "thruk-frontal":
        return sh(f"kubectl -n {NS} get pods --no-headers | awk '/^thruk-frontal/{{print $1; exit}}'")
    sys.exit("panne inconnue : " + nom)


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("mode", choices=["panne", "observer", "analyser"])
    a.add_argument("argument", nargs="*")
    a.add_argument("--brutal", action="store_true")
    a.add_argument("--sortie", default="essai-pannes.json")
    a.add_argument("--stabilisation", type=int, default=240, help="secondes d'observation après la panne")
    a = a.parse_args()
    pf = subprocess.Popen(f"kubectl -n monitoring port-forward svc/monitoring-kube-prometheus-prometheus {PROM.rsplit(':', 1)[1]}:9090",
                          shell=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(4)
    rapport = {"mode": a.mode}
    try:
        if a.mode == "analyser":
            t0, fin = epoch(a.argument[0]), epoch(a.argument[1])
            rapport["fenetre"] = [a.argument[0], a.argument[1]]
            rapport["journal"] = analyser_journal(lire_journal(t0 - 120, fin), t0, fin)
            rapport["prometheus"] = prometheus(t0, fin)
        else:
            sondes = Sondes()
            sondes.start()
            time.sleep(45)  # régime établi avant la panne
            rapport["verrous_avant"] = verrous()
            if a.mode == "panne":
                nom = a.argument[0]
                pod = choisir(nom)
                rapport.update({"panne": nom, "pod": pod, "brutal": a.brutal})
                t0 = time.time()
                options = "--grace-period=0 --force" if a.brutal else ""
                sh(f"kubectl -n {NS} delete pod {pod} {options} --wait=false")
                rapport["instant_panne"] = iso(t0)
                attente = a.stabilisation
            else:
                t0 = time.time()
                attente = int(a.argument[0])
                rapport["instant_debut"] = iso(t0)
            time.sleep(attente)
            fin = time.time()
            rapport["verrous_apres"] = verrous()
            sondes.arret = True
            time.sleep(2)
            rapport["thruk_et_pods"] = analyser_sondes(sondes, t0, fin)
            time.sleep(30)  # le journal écrit par lots : laisser vider la file
            rapport["journal"] = analyser_journal(lire_journal(t0 - 120, fin), t0, fin)
            rapport["prometheus"] = prometheus(t0, fin)
            rj = rapport["journal"]
            rapport["zero_downtime"] = (rapport["thruk_et_pods"]["echecs_thruk"] == 0 and rj["secondes_sans_controle"] == 0 and rj["objets_avec_trou"] == 0)
    finally:
        pf.terminate()
    texte = json.dumps(rapport, indent=1, ensure_ascii=False)
    open(a.sortie, "w").write(texte)
    print(texte)


if __name__ == "__main__":
    main()
