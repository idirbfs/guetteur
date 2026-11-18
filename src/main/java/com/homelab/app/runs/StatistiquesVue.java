package com.homelab.app.runs;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Réponse de {@code GET /runs/statistiques} (contrat : {@code docs/superpowers/plans/2026-11-18-page-runs-contrat.md}).
 * Les valeurs en ms sont arrondies ; {@code null} = aucune donnée.
 */
public record StatistiquesVue(Indicateurs indicateurs, EnCours enCours, String pas, List<Point> series,
                              Map<String, List<Part>> repartitions, Map<String, List<LigneClassement>> classements,
                              Histogramme histogrammeDuree, Histogramme histogrammeRetard, List<String> filtresIgnores) {

    public record Indicateurs(long total, long ok, long ko, long sautes, long arretes, Double tauxSucces, long relances,
                              Long dureeMoyMs, Long dureeP50Ms, Long dureeP95Ms, Long dureeP99Ms, Long dureeMaxMs,
                              Long retardMoyMs, Long retardP50Ms, Long retardP95Ms, Long retardP99Ms, Long retardMaxMs,
                              double debitParMinute) {
    }

    public record EnCours(long enAttente, long enCours, Map<String, Long> parType, List<ParAgent> parAgent,
                          List<ParInstance> parInstance, Instant plusAncienDebut) {
    }

    public record ParAgent(long id, String nom, long n) {
    }

    public record ParInstance(String id, long n) {
    }

    public record Point(Instant t, long ok, long ko, long sautes, long arretes, long demarres, Long dureeP50Ms,
                        Long dureeP95Ms, Long retardP50Ms, Long retardP95Ms) {
    }

    /** Part d'une répartition : {@code cle} est la valeur à reposer dans le filtre correspondant. */
    public record Part(String cle, String libelle, long n) {
    }

    /** Ligne d'un classement : {@code valeur} = p95 en ms ou nombre, selon le classement. */
    public record LigneClassement(long id, String libelle, String chaine, long valeur, long n) {
    }

    /** Histogramme à 12 tranches : bornes hautes en ms, la dernière ({@code null}) est ouverte. */
    public record Histogramme(List<Long> bornesMs, List<Long> nombres) {
    }
}
