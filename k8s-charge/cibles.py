#!/usr/bin/env python3
"""Cibles factices du test de charge : acceptent la connexion TCP puis la ferment, comme un port ouvert.

Écoute sur la boucle locale du pod (les contrôles de scripts/generer-config.py ne sortent jamais du pod).
Port 8081 : « http » et les contrôles remplacés par check_tcp. Port 5666 : agent NRPE v2 en clair (check_nrpe -n) : lit
une requête de 1036 octets, répond OK (code 0) ; une connexion qui n'envoie rien (check_tcp de « agent nrpe ») est
simplement fermée.
"""
import asyncio
import struct
import zlib

TAILLE = 1036


def reponse(texte):
    corps = struct.pack(">hhIh", 2, 2, 0, 0) + texte.encode().ljust(1024, b"\0") + b"\0\0"
    return corps[:4] + struct.pack(">I", zlib.crc32(corps)) + corps[8:]


async def accepter(lecteur, ecrivain):
    ecrivain.close()


async def agent_nrpe(lecteur, ecrivain):
    try:
        requete = await lecteur.readexactly(TAILLE)
        commande = requete[10:].split(b"\0", 1)[0].decode()
        ecrivain.write(reponse(f"OK - {commande} | valeur=1;5;10;0"))
        await ecrivain.drain()
    except (asyncio.IncompleteReadError, ConnectionError):
        pass
    finally:
        ecrivain.close()


async def main():
    await asyncio.start_server(accepter, "127.0.0.1", 8081, backlog=4096)
    await asyncio.start_server(agent_nrpe, "127.0.0.1", 5666, backlog=4096)
    await asyncio.Event().wait()


asyncio.run(main())
