"""Client HTTP de l'ordonnanceur APP0000 (utilisé par les scripts de charge).

Le cluster est joint par l'ingress (192.168.20.100) avec le nom d'hôte
``app0000.homelab.local`` : la vérification TLS est conservée (CA mkcert du
cluster), seule la résolution DNS est forcée vers l'IP de l'ingress.
"""

from __future__ import annotations

import http.client
import json
import os
import socket
import ssl
import time
from typing import Any

HOTE_PAR_DEFAUT = os.environ.get("APP0000_HOTE", "app0000.homelab.local")
IP_PAR_DEFAUT = os.environ.get("APP0000_IP", "192.168.20.100")
PORT_PAR_DEFAUT = int(os.environ.get("APP0000_PORT", "443"))
BASE_PAR_DEFAUT = os.environ.get("APP0000_BASE", "/api/v1")
CA_PAR_DEFAUT = os.environ.get("APP0000_CA", "/tmp/opencode/ca.crt")
OPERATEUR_PAR_DEFAUT = os.environ.get("APP0000_OPERATEUR", "seed-100k")
# APP0000_HTTP=1 : HTTP en clair (instance locale, ex. http://127.0.0.1:8080), jamais pour le cluster
HTTP_CLAIR = os.environ.get("APP0000_HTTP", "") == "1"


class ErreurApi(Exception):
    """Erreur HTTP renvoyée par l'API (le corps est conservé pour le diagnostic)."""

    def __init__(self, statut: int, chemin: str, corps: str):
        super().__init__(f"HTTP {statut} sur {chemin} : {corps[:400]}")
        self.statut = statut
        self.chemin = chemin
        self.corps = corps


class _ConnexionTLS(http.client.HTTPSConnection):
    """HTTPSConnection dont le SNI et la vérification portent sur le nom d'hôte,
    même si la connexion TCP est établie sur une IP."""

    def __init__(self, ip: str, port: int, contexte: ssl.SSLContext, nom_hote: str, delai: float):
        super().__init__(ip, port, timeout=delai, context=contexte)
        self._nom_hote = nom_hote

    def connect(self) -> None:  # pragma: no cover - réseau
        sock = socket.create_connection((self.host, self.port), self.timeout)
        self.sock = self._context.wrap_socket(sock, server_hostname=self._nom_hote)


class Ordonnanceur:
    """Client minimal de l'API APP0000 (JSON)."""

    def __init__(
        self,
        base: str = BASE_PAR_DEFAUT,
        hote: str = HOTE_PAR_DEFAUT,
        ip: str = IP_PAR_DEFAUT,
        port: int = PORT_PAR_DEFAUT,
        ca: str = CA_PAR_DEFAUT,
        operateur: str = OPERATEUR_PAR_DEFAUT,
        delai: float = 60.0,
    ):
        self.base = base.rstrip("/")
        self.hote = hote
        self.ip = ip
        self.port = port
        self.operateur = operateur
        self.delai = delai
        self._contexte = ssl.create_default_context(cafile=ca if os.path.exists(ca) else None)
        self._contexte.check_hostname = True
        self._contexte.verify_mode = ssl.CERT_REQUIRED

    # ---- bas niveau ----

    def _connexion(self) -> http.client.HTTPConnection:
        if HTTP_CLAIR:
            return http.client.HTTPConnection(self.ip, self.port, timeout=self.delai)
        return _ConnexionTLS(self.ip, self.port, self._contexte, self.hote, self.delai)

    def requete(self, methode: str, chemin: str, corps: Any = None, params: dict | None = None) -> Any:
        url = self.base + chemin
        if params:
            paires = "&".join(f"{k}={v}" for k, v in params.items() if v is not None)
            if paires:
                url += "?" + paires
        donnees = None
        entetes = {
            "Host": self.hote,
            "Accept": "application/json",
            "X-Operator": self.operateur,
        }
        if corps is not None:
            donnees = json.dumps(corps, ensure_ascii=False).encode("utf-8")
            entetes["Content-Type"] = "application/json; charset=utf-8"
        for tentative in range(3):
            try:
                conn = self._connexion()
                conn.request(methode, url, body=donnees, headers=entetes)
                rep = conn.getresponse()
                brut = rep.read().decode("utf-8", "replace")
                conn.close()
                if rep.status >= 400:
                    raise ErreurApi(rep.status, chemin, brut)
                if not brut:
                    return None
                try:
                    return json.loads(brut)
                except json.JSONDecodeError:
                    return brut
            except (OSError, http.client.HTTPException) as exc:
                if tentative == 2:
                    raise
                time.sleep(0.5 * (tentative + 1))
        return None

    # ---- raccourcis ----

    def get(self, chemin: str, **params) -> Any:
        return self.requete("GET", chemin, None, params or None)

    def post(self, chemin: str, corps: Any = None) -> Any:
        return self.requete("POST", chemin, corps)

    def put(self, chemin: str, corps: Any = None) -> Any:
        return self.requete("PUT", chemin, corps)

    def delete(self, chemin: str) -> Any:
        return self.requete("DELETE", chemin)

    # ---- ressources ----

    def applications(self) -> dict[str, int]:
        """Index code d'application -> identifiant."""
        return {a["code"]: a["id"] for a in self.get("/applications")}

    def chains(self) -> list[dict]:
        return self.get("/chains")

    def jobs(self, application_id: int) -> list[dict]:
        return self.get("/jobs", applicationId=application_id)

    def creer_application(self, code: str, nom: str, description: str = "") -> int:
        return self.post("/applications", {"code": code, "name": nom, "description": description})["id"]

    def creer_chaine(self, application_id: int, nom: str, description: str = "") -> dict:
        return self.post("/chains", {"applicationId": application_id, "name": nom, "description": description})

    def publier_conception(self, chain_id: int, corps: dict) -> dict:
        return self.put(f"/chains/{chain_id}/design", corps)

    def creer_declencheur(self, target_id: int, schedule_type: str = "MANUAL", **kwargs) -> dict:
        corps = {"targetId": target_id, "scheduleType": schedule_type, "enabled": True}
        corps.update(kwargs)
        return self.post("/triggers", corps)

    def declencher(self, trigger_id: int) -> Any:
        return self.post(f"/triggers/{trigger_id}/fire")

    def runs(self, production_id: int) -> list[dict]:
        return self.get(f"/productions/{production_id}/runs")

    def productions(self, **params) -> Any:
        return self.get("/productions", **params)
