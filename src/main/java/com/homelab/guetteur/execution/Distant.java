package com.homelab.guetteur.execution;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Exécution par les workers d'une zone. {@code null} : aucun résultat, le contrôle sera refait. */
public interface Distant {

    CompletableFuture<ResultatControle> soumettre(String zone, List<String> arguments);
}
