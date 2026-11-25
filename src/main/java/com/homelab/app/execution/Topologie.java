package com.homelab.app.execution;

import java.util.List;

/**
 * Place d'un run dans le graphe de sa production, en identifiants de runs : les runs dont il dépend et ceux qui dépendent de
 * lui. Écrite à la création ; sert au magasin à ne réinscrire une production à évaluer que lorsque la fin d'un run peut
 * débloquer un successeur (ou clore la production), au lieu de la réévaluer à chaque fin.
 */
public record Topologie(List<Long> precedents, List<Long> suivants) {
}
