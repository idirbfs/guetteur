package com.homelab.app.execution;

import java.util.List;

/** Une page du parcours des productions actives ; {@code curseur} vaut {@code "0"} quand le parcours est terminé. */
public record PageProductions(List<Long> ids, String curseur) {
}
