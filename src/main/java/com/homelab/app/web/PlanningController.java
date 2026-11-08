package com.homelab.app.web;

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
        boolean openAll = auth.allowedAppsCodes().contains("*");
        return planningService.plan(days).stream()
                .filter(p -> openAll || auth.canAccessApplication(p.applicationCode()))
                .toList();
    }
}
