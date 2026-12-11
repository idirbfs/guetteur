#!/usr/bin/env python3
"""Cibles factices du test de charge : acceptent la connexion TCP puis la ferment, comme un port ouvert.

Écoute sur la boucle locale du pod (les contrôles de scripts/generer-config.py ne sortent jamais du pod).
Port 8081 : « http » ; port 5666 : « agent nrpe » et les contrôles remplacés par check_tcp.
"""
import asyncio


async def accepter(lecteur, ecrivain):
    ecrivain.close()


async def main():
    for port in (8081, 5666):
        await asyncio.start_server(accepter, "127.0.0.1", port, backlog=4096)
    await asyncio.Event().wait()


asyncio.run(main())
