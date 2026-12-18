package com.homelab.guetteur.versionnee;

import java.util.List;

/** Une ligne « ensemble actif » : un lot par application, numérotée dans l'ordre. */
public record Ensemble(long numero, long instant, List<Long> lots) {
}
