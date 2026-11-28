package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.scheduler.PlanningService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "Exploitation", description = "Compteurs d'exploitation, planning et simulation, vidange des instances")
@RestController
@RequestMapping("/api/v1/planning")
public class PlanningController {

    private final PlanningService planningService;
    private final AppAuth auth;

    public PlanningController(PlanningService planningService, AppAuth auth) {
        this.planningService = planningService;
        this.auth = auth;
    }

    @GetMapping
    public List<PlanningService.ChainPlan> planning(@RequestParam(defaultValue = "14") int days) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.PLANNING, ActionDroit.READ);
        return planningService.plan(days).stream()
                .filter(p -> lisibles.permet(p.chainId(), p.environmentCode()))
                .toList();
    }

    /**
     * Simulation « et si » (lecture seule) : planning recalculé comme si les jours {@code ferie} étaient fermés et les
     * jours {@code ouvert} ouverts dans les calendriers {@code calendrier} (tous si absent), avec le différentiel.
     */
    @GetMapping("/simulation")
    public PlanningService.Simulation simulation(
            @RequestParam(name = "jours", defaultValue = "14") int jours,
            @RequestParam(name = "ferie", required = false) List<java.time.LocalDate> ferie,
            @RequestParam(name = "ouvert", required = false) List<java.time.LocalDate> ouvert,
            @RequestParam(name = "calendrier", required = false) List<Long> calendrier) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.PLANNING, ActionDroit.READ);
        var hypothese = new PlanningService.Hypothese(
                ferie == null ? Set.of() : Set.copyOf(ferie),
                ouvert == null ? Set.of() : Set.copyOf(ouvert),
                calendrier == null ? Set.of() : Set.copyOf(calendrier));
        var simulation = planningService.simuler(jours, hypothese);
        return new PlanningService.Simulation(
                simulation.planning().stream()
                        .filter(p -> lisibles.permet(p.chainId(), p.environmentCode())).toList(),
                simulation.differences().stream()
                        .filter(d -> lisibles.permet(d.chainId(), d.environmentCode())).toList());
    }
}
