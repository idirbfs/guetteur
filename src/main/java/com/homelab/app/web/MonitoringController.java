package com.homelab.app.web;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/** Consultation seule pour l'instant : la création est réservée au moteur (dashboard). */
@RestController
@RequestMapping({"/api/v1", "/api"})
public class MonitoringController {

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final AppAuth auth;

    public MonitoringController(ProductionRepository productionRepository, RunRepository runRepository, AppAuth auth) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.auth = auth;
    }

    @GetMapping("/productions")
    public List<Production> productions(@RequestParam(required = false) LocalDate date,
                                        @RequestParam(required = false) Long chainId) {
        return filterAllowed(productionRepository.findAll().stream()
                .filter(p -> date == null || date.equals(p.getDateProduction()))
                .filter(p -> chainId == null || chainId.equals(p.getChain().getId()))
                .toList());
    }

    private List<Production> filterAllowed(List<Production> list) {
        if (auth.allowedAppsCodes().contains("*")) {
            return list;
        }
        return list.stream()
                .filter(p -> auth.canAccessApplication(p.getChain().getApplication().getCode()))
                .toList();
    }

    @GetMapping("/productions/{id}/runs")
    public List<Run> runs(@PathVariable Long id) {
        return runRepository.findByProductionId(id);
    }
}
