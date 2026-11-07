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

/** Consultation seule pour l'instant : la création est réservée au moteur (jalon 2). */
@RestController
@RequestMapping("/api")
public class MonitoringController {

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;

    public MonitoringController(ProductionRepository productionRepository, RunRepository runRepository) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
    }

    @GetMapping("/productions")
    public List<Production> productions(@RequestParam(required = false) LocalDate date,
                                        @RequestParam(required = false) Long chainId) {
        if (date != null) {
            return productionRepository.findByDateProductionOrderByChainAsc(date);
        }
        if (chainId != null) {
            return productionRepository.findByChainIdOrderByDateProductionDesc(chainId);
        }
        return productionRepository.findAll();
    }

    @GetMapping("/productions/{id}/runs")
    public List<Run> runs(@PathVariable Long id) {
        return runRepository.findByProductionId(id);
    }
}
