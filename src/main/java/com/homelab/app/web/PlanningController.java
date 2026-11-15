package com.homelab.app.web;

import java.util.Set;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.scheduler.PlanningService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/planning", "/api/planning"})
public class PlanningController {

    private final PlanningService planningService;
    private final AppAuth auth;

    public PlanningController(PlanningService planningService, AppAuth auth) {
        this.planningService = planningService;
        this.auth = auth;
    }

    @GetMapping
    public List<PlanningService.ChainPlan> planning(@RequestParam(defaultValue = "14") int days) {
        Set<String> lisibles = auth.applicationsLisibles(TypeDroit.PLANNING);
        return planningService.plan(days).stream()
                .filter(p -> AppAuth.dans(lisibles, p.applicationCode()))
                .toList();
    }
}
