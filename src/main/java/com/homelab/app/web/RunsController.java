package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.runs.FiltresRuns;
import com.homelab.app.runs.ListeRuns;
import com.homelab.app.runs.ListeRuns.PageRuns;
import com.homelab.app.runs.RunLigne;
import com.homelab.app.runs.StatistiquesRuns;
import com.homelab.app.runs.StatistiquesVue;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Page Runs : liste filtrable des runs (droit {@code PRODUCTION:READ}, filtré par les portées lisibles). */
@Tag(name = "Runs", description = "Liste et statistiques des runs")
@RestController
@RequestMapping("/api/v1/runs")
public class RunsController {

    /** Réponse de la liste : {@code lignes} et {@code suivant} (curseur opaque, nul s'il n'y a plus de page). */
    public record ListeReponse(List<RunLigne> lignes, String suivant) {
    }

    private final ListeRuns liste;
    private final StatistiquesRuns statistiques;
    private final AppAuth auth;
    private final ClockService horloge;

    public RunsController(ListeRuns liste, StatistiquesRuns statistiques, AppAuth auth, ClockService horloge) {
        this.liste = liste;
        this.statistiques = statistiques;
        this.auth = auth;
        this.horloge = horloge;
    }

    @GetMapping
    public ListeReponse liste(@RequestParam Map<String, String> parametres) {
        FiltresRuns filtres = FiltresRuns.depuis(parametres, horloge.now());
        ListeRuns.Tri tri = ListeRuns.Tri.depuis(parametres.get("tri"));
        int taille = ListeRuns.taille(entierOptionnel(parametres.get("taille")));
        PageRuns page = liste.lire(filtres, tri, taille, parametres.get("curseur"),
                auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ));
        return new ListeReponse(page.lignes(), page.suivant());
    }

    /** Statistiques de la page (indicateurs, en cours, séries, répartitions, classements, histogrammes) en un appel. */
    @GetMapping("/statistiques")
    public StatistiquesVue statistiques(@RequestParam Map<String, String> parametres) {
        FiltresRuns filtres = FiltresRuns.depuis(parametres, horloge.now());
        return statistiques.calculer(filtres, auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ));
    }

    private static Integer entierOptionnel(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            throw new RequeteInvalide("« taille » invalide : entier attendu");
        }
    }
}
