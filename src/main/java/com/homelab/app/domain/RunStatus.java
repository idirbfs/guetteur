package com.homelab.app.domain;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

public enum RunStatus {
    WAITING,
    PENDING,
    RUNNING,
    DONE_OK,
    DONE_KO,
    ABORTED,
    HELD,
    SKIPPED;

    /** Statuts définitifs d'un run (plus aucune transition du moteur). */
    public static final Set<RunStatus> TERMINAUX = EnumSet.of(DONE_OK, DONE_KO, ABORTED, SKIPPED);

    /** Liste SQL {@code 'A','B'} des noms d'un ensemble de statuts, pour les requêtes JDBC écrites à la main. */
    public static String enSql(Collection<? extends Enum<?>> statuts) {
        return statuts.stream().map(s -> "'" + s.name() + "'").sorted().collect(Collectors.joining(","));
    }
}
