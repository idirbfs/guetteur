package com.homelab.app.runs;

import java.time.Instant;
import java.time.LocalDate;

/** Une ligne de la liste des runs (contrat de la page Runs) ; les champs absents valent {@code null}. */
public record RunLigne(
        long id, long productionId, LocalDate dateProduction, long chaineId, String chaine, String application,
        String environnement, long jobId, String job, String type, String statut, int tentative,
        Instant debut, Instant fin, Long dureeMs, Long retardMs, Integer codeSortie, String agent, String instance,
        String extrait) {
}
