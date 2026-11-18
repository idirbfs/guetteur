package com.homelab.app.web;

import com.homelab.app.runs.FiltresRuns;
import com.homelab.app.runs.ListeRuns;
import com.homelab.app.runs.ListeRuns.PageRuns;
import com.homelab.app.runs.RunLigne;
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
@RestController
@RequestMapping({"/api/v1/runs", "/api/runs"})
public class RunsController {

    /** Réponse de la liste : {@code lignes} et {@code suivant} (curseur opaque, nul s'il n'y a plus de page). */
    public record ListeReponse(List<RunLigne> lignes, String suivant) {
    }

    private final ListeRuns liste;
    private final AppAuth auth;
    private final ClockService horloge;

    public RunsController(ListeRuns liste, AppAuth auth, ClockService horloge) {
        this.liste = liste;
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

    private static Integer entierOptionnel(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("« taille » invalide : entier attendu");
        }
    }
}
