package com.homelab.app.execution;

/**
 * Run retiré de sa file de prêts par une réplique. Le {@code jeton} ({@code <instance>:<nonce>}) prouve la prise : seul son
 * porteur peut démarrer le run. Aucun secret ni payload.
 */
public record Prise(long productionId, long runId, String jeton) {
}
