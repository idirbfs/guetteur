"""Génération du catalogue de jobs de charge à partir de l'inventaire réel.

Le catalogue est une matrice de soak test : chaque *cas de test* est un contrôle
réel sur l'infrastructure (joignabilité d'un port, lecture de métriques, appel
HTTP, dump PostgreSQL, Job Kubernetes...) et il est répété pour fournir le
volume demandé. Chaque répétition est un job distinct (nom unique) afin que le
moteur, l'UI et l'audit les traitent comme des jobs ordinaires.

Trois opérateurs couverts : SHELL (exécution dans le pod APP0000), HTTP
(client Java), K8S_JOB (vrais Jobs batch/v1 dans le cluster).
"""

from __future__ import annotations

import json
import os
import urllib.parse
from dataclasses import dataclass, field, asdict

RACINE = os.path.dirname(os.path.abspath(__file__))
CHEMIN_INVENTAIRE = os.path.join(RACINE, "inventaire-infra.json")


@dataclass
class CasTest:
    """Un cas de test réel, répétable."""

    famille: str
    application: str
    type: str
    cle: str
    payload: str
    description: str
    timeout: int = 30
    retry: int = 0
    attendu: str = "OK"
    poids: int = 1

    def nom(self, index: int) -> str:
        return f"{self.cle}-{index:05d}"


@dataclass
class Job:
    nom: str
    application: str
    type: str
    payload: str
    description: str
    timeout: int
    retry: int
    attendu: str
    famille: str
    cle: str
    tags: list = field(default_factory=list)


def charger_inventaire(chemin: str = CHEMIN_INVENTAIRE) -> dict:
    with open(chemin, encoding="utf-8") as f:
        return json.load(f)


# --------------------------------------------------------------------------
# Construction des cas de test
# --------------------------------------------------------------------------

def _cibles_tcp(inv: dict) -> list[tuple[str, str, int]]:
    """(nom, ip, port) de toutes les joignabilités TCP vérifiées."""
    cibles: list[tuple[str, str, int]] = []
    for pve in inv["proxmox"]:
        cibles.append((pve["nom"], pve["ip"], pve["api_port"]))
        cibles.append((pve["nom"], pve["ip"], pve["ssh_port"]))
        cibles.append((pve["nom"], pve["ip"], pve["exporter_port"]))
    for vm in inv["vms"]:
        for port in vm["ports"]:
            cibles.append((vm["nom"], vm["ip"], port))
    ing = inv["cluster"]["ingress_ip"]
    cibles.append(("ingress", ing, inv["cluster"]["ingress_http"]))
    cibles.append(("ingress", ing, inv["cluster"]["ingress_https"]))
    return cibles


def cas_shell(inv: dict) -> list[CasTest]:
    cas: list[CasTest] = []

    # 1. Joignabilité TCP de chaque service exposé par l'infra.
    for nom, ip, port in _cibles_tcp(inv):
        cle = f"tcp-{nom}-{port}"
        cas.append(CasTest(
            famille="tcp", application="CHARGE-INFRA", type="SHELL", cle=cle,
            payload=(
                f"nc -z -w3 {ip} {port} >/dev/null 2>&1 && echo 'TCP OK {ip}:{port}' "
                f"|| {{ echo 'TCP KO {ip}:{port}'; exit 1; }}"
            ),
            description=f"Joignabilité TCP de {nom} ({ip}:{port})",
            timeout=15, poids=3))

    # 2. Lecture de métriques node-exporter (charge CPU, mémoire, disque).
    for exp in inv["exporters"]:
        cle = f"metrics-{exp['nom']}"
        cas.append(CasTest(
            famille="metrics", application="CHARGE-INFRA", type="SHELL", cle=cle,
            payload=(
                f"wget -qO- --timeout=8 http://{exp['ip']}:{exp['port']}/metrics 2>/dev/null "
                f"| grep -m1 '^node_load1 ' || {{ echo 'metrique node_load1 absente'; exit 1; }}"
            ),
            description=f"Métriques node-exporter de {exp['nom']} ({exp['ip']})",
            timeout=25, poids=2))

    # 3. Contrôle de disponibilité HTTP fait par le shell (wget).
    for svc in inv["services_http"][:12]:
        cle = f"sante-{svc['nom']}"
        cas.append(CasTest(
            famille="sante-shell", application="CHARGE-INFRA", type="SHELL", cle=cle,
            payload=(
                f"wget -qO- --timeout=8 '{svc['url']}' >/dev/null 2>&1 && echo 'HTTP OK {svc['nom']}' "
                f"|| {{ echo 'HTTP KO {svc['nom']}'; exit 1; }}"
            ),
            description=f"Disponibilité HTTP de {svc['nom']} (shell)",
            timeout=25, poids=2))

    # 4. Résolution DNS (coredns du cluster et entrées homelab.local).
    for nom in inv["noms_dns"]:
        cas.append(CasTest(
            famille="dns", application="CHARGE-INFRA", type="SHELL", cle=f"dns-{nom.replace('.', '-')}",
            payload=(
                f"nslookup '{nom}' >/dev/null 2>&1 && echo 'DNS OK {nom}' "
                f"|| {{ echo 'DNS KO {nom}'; exit 1; }}"
            ),
            description=f"Résolution DNS de {nom}",
            timeout=15, poids=1))

    # 5. Auto-diagnostic du pod qui exécute le job.
    for cle, cmd in (
        ("df", "df -h / | tail -1"),
        ("mem", "free -m 2>/dev/null | head -2 || cat /proc/meminfo | head -2"),
        ("charge", "cat /proc/loadavg; echo '---'; uptime 2>/dev/null || true"),
    ):
        cas.append(CasTest(
            famille="autodiag", application="CHARGE-INFRA", type="SHELL", cle=f"autodiag-{cle}",
            payload=cmd, description=f"Auto-diagnostic du pod d'exécution ({cle})",
            timeout=15, poids=1))

    # 6. Page d'accueil de l'API Proxmox (contrôle de l'API, sans jeton).
    for pve in inv["proxmox"]:
        cas.append(CasTest(
            famille="proxmox", application="CHARGE-INFRA", type="SHELL", cle=f"proxmox-{pve['nom']}",
            payload=(
                f"wget -qS -O- --timeout=8 http://{pve['ip']}:{pve['api_port']}/ 2>&1 "
                f"| grep -m1 'HTTP/' || echo 'pas de reponse HTTP'"
            ),
            description=f"Réponse HTTP de l'API Proxmox {pve['nom']}",
            timeout=25, poids=1))

    return cas


def cas_http(inv: dict) -> list[CasTest]:
    cas: list[CasTest] = []

    # 1. Santé HTTP de chaque service du cluster.
    for svc in inv["services_http"]:
        cas.append(CasTest(
            famille="sante-http", application="CHARGE-API", type="HTTP", cle=f"http-{svc['nom']}",
            payload=json.dumps({"url": svc["url"], "method": "GET"}, ensure_ascii=False),
            description=f"Santé HTTP de {svc['nom']} ({svc['famille']})",
            timeout=30, poids=4))

    # 2. Requêtes PromQL réelles sur le Prometheus du cluster.
    for i, requete in enumerate(inv["requetes_prometheus"]):
        url = ("http://monitoring-kube-prometheus-prometheus.monitoring.svc.cluster.local:9090"
               "/api/v1/query?query=" + urllib.parse.quote(requete, safe=""))
        cas.append(CasTest(
            famille="prometheus", application="CHARGE-API", type="HTTP", cle=f"prom-{i:02d}",
            payload=json.dumps({"url": url, "method": "GET"}, ensure_ascii=False),
            description=f"Requête PromQL : {requete}",
            timeout=30, poids=3))

    # 3. Requêtes LogQL sur Loki.
    for i, requete in enumerate(inv["requetes_loki"]):
        url = ("http://loki.monitoring.svc.cluster.local:3100/loki/api/v1/query_range"
               "?query=" + urllib.parse.quote(requete, safe=""))
        cas.append(CasTest(
            famille="loki", application="CHARGE-API", type="HTTP", cle=f"loki-{i:02d}",
            payload=json.dumps({"url": url, "method": "GET"}, ensure_ascii=False),
            description=f"Requête LogQL : {requete}",
            timeout=30, poids=1))

    return cas


def cas_k8s(inv: dict) -> list[CasTest]:
    cas: list[CasTest] = []

    # 1. Sondes réseau depuis un vrai pod du cluster (image busybox).
    for nom, ip, port in _cibles_tcp(inv)[:14]:
        cle = f"probe-{nom}-{port}"
        cas.append(CasTest(
            famille="probe-k8s", application="CHARGE-K8S", type="K8S_JOB", cle=cle,
            payload=json.dumps({
                "image": "busybox:1.36",
                "command": ["/bin/sh", "-c"],
                "args": [f"nc -z -w5 {ip} {port} && echo 'PROBE OK {ip}:{port}' || "
                         f"{{ echo 'PROBE KO {ip}:{port}'; exit 1; }}"],
            }, ensure_ascii=False),
            description=f"Sonde TCP depuis un pod vers {ip}:{port}",
            timeout=60, poids=2))

    # 2. Lecture de métriques depuis un pod (point de vue « réseau du cluster »).
    for exp in inv["exporters"][:4]:
        cas.append(CasTest(
            famille="metriques-k8s", application="CHARGE-K8S", type="K8S_JOB", cle=f"k8s-metrics-{exp['nom']}",
            payload=json.dumps({
                "image": "busybox:1.36",
                "command": ["/bin/sh", "-c"],
                "args": [f"wget -qO- --timeout=8 http://{exp['ip']}:{exp['port']}/metrics "
                         f"| grep -m1 '^node_memory_MemAvailable_bytes'"],
            }, ensure_ascii=False),
            description=f"Mémoire disponible vue depuis un pod sur {exp['nom']}",
            timeout=60, poids=1))

    # 3. Sauvegarde réelle d'une base (pg_dump compressé, taille mesurée).
    for base in inv["bases"]:
        cle = base["nom"]
        cas.append(CasTest(
            famille="dump-bdd", application="CHARGE-BKP", type="K8S_JOB", cle=f"dump-{cle}",
            payload=json.dumps({
                "image": "postgres:16-alpine",
                "command": ["/bin/sh", "-c"],
                "args": ["set -e; "
                         "PGPASSWORD=\"$PGPASSWORD\" pg_dump -h " + base["hote"] + " -p "
                         + str(base["port"]) + " -U " + base["role"] + " -d " + base["base"]
                         + " --no-owner --no-acl | gzip -1 | wc -c"],
                "env": {"PGPASSWORD": "{{" + base["variable_secret"] + "}}"},
            }, ensure_ascii=False),
            description=f"Backup PostgreSQL réel de la base {base['base']} (pg_dump compressé)",
            timeout=300, poids=1))

    # 4. Contrôles SQL lecture seule sur la base airflow.
    for i, sql in enumerate((
        "select count(*) from pg_tables where schemaname='public'",
        "select pg_size_pretty(pg_database_size('airflow'))",
        "select count(*) from pg_stat_activity",
        "select max(backend_start) from pg_stat_activity",
    )):
        cas.append(CasTest(
            famille="sql-bdd", application="CHARGE-BKP", type="K8S_JOB", cle=f"sql-{i:02d}",
            payload=json.dumps({
                "image": "postgres:16-alpine",
                "command": ["/bin/sh", "-c"],
                "args": ["PGPASSWORD=\"$PGPASSWORD\" psql -h 192.168.1.13 -p 5432 -U airflow "
                         "-d airflow -tAc \"" + sql + "\""],
                "env": {"PGPASSWORD": "{{MDP_AIRFLOW}}"},
            }, ensure_ascii=False),
            description=f"Contrôle SQL lecture seule : {sql}",
            timeout=120, poids=1))

    # 5. Cas en échec attendu : ils exercent les chemins KO du moteur.
    for cle, payload, description in (
        ("port-ferme", json.dumps({
            "image": "busybox:1.36", "command": ["/bin/sh", "-c"],
            "args": ["nc -z -w3 192.168.1.13 65432 && echo 'port ouvert (inattendu)' || "
                     "{ echo 'port 65432 fermé (attendu)'; exit 1; }"]}),
         "Sonde vers un port fermé (échec attendu)"),
        ("api-interdite", json.dumps({
            "url": "http://kubernetes.default.svc:443/api/v1/nodes", "method": "GET"}),
         "Requête en clair vers le port TLS de l'API Kubernetes (échec attendu)"),
        ("chemin-inexistant", json.dumps({
            "url": "http://app.app0000.svc.cluster.local/actuator/inexistant", "method": "GET"}),
         "Chemin inexistant sur l'ordonnanceur (échec attendu)"),
    ):
        type_job = "K8S_JOB" if "image" in payload else "HTTP"
        app = "CHARGE-K8S" if type_job == "K8S_JOB" else "CHARGE-API"
        cas.append(CasTest(
            famille="ko-attendu", application=app, type=type_job, cle=cle,
            payload=payload, description=description, timeout=60, poids=5, attendu="KO"))

    return cas


def tous_cas(inv: dict) -> list[CasTest]:
    return cas_shell(inv) + cas_http(inv) + cas_k8s(inv)


# --------------------------------------------------------------------------
# Expansion en catalogue
# --------------------------------------------------------------------------

def construire_catalogue(inv: dict, total: int = 100_000) -> list[Job]:
    """Développe les cas de test en `total` jobs distincts (répartition pondérée)."""
    cas = tous_cas(inv)
    somme_poids = sum(c.poids for c in cas)
    quotas = {i: int(total * c.poids / somme_poids) for i, c in enumerate(cas)}
    # Le reliquat est réparti sur les cas les plus nombreux, pour tomber juste sur `total`.
    reliquat = total - sum(quotas.values())
    ordre = sorted(range(len(cas)), key=lambda i: (-quotas[i], i))
    for k in range(reliquat):
        quotas[ordre[k % len(ordre)]] += 1

    jobs: list[Job] = []
    for i, cas in enumerate(cas):
        for n in range(quotas[i]):
            jobs.append(Job(
                nom=cas.nom(n),
                application=cas.application,
                type=cas.type,
                payload=cas.payload,
                description=cas.description,
                timeout=cas.timeout,
                retry=cas.retry,
                attendu=cas.attendu,
                famille=cas.famille,
                cle=cas.cle,
            ))
    return jobs


if __name__ == "__main__":
    import argparse

    parseur = argparse.ArgumentParser(description="Aperçu du catalogue de jobs")
    parseur.add_argument("--total", type=int, default=100_000)
    parseur.add_argument("--apercu", type=int, default=5)
    args = parseur.parse_args()

    inv = charger_inventaire()
    catalogue = construire_catalogue(inv, args.total)
    print(f"{len(catalogue)} jobs générés")
    par_type: dict[str, int] = {}
    par_famille: dict[str, int] = {}
    for j in catalogue:
        par_type[j.type] = par_type.get(j.type, 0) + 1
        par_famille[j.famille] = par_famille.get(j.famille, 0) + 1
    print("par type :", dict(sorted(par_type.items())))
    print("par famille :", dict(sorted(par_famille.items())))
    for j in catalogue[: args.apercu]:
        print(f"\n- {j.nom} [{j.type}] {j.application}\n  {j.description}\n  {j.payload[:220]}")
