package com.homelab.app.web;

import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Consultation seule pour l'instant : la création est réservée au moteur (dashboard). */
@RestController
@RequestMapping({"/api/v1", "/api"})
public class MonitoringController {

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final AppAuth auth;
    private final com.homelab.app.scheduler.VariableService variables;

    public MonitoringController(ProductionRepository productionRepository, RunRepository runRepository, AppAuth auth,
                                com.homelab.app.scheduler.VariableService variables) {
        this.variables = variables;
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.auth = auth;
    }

    /**
     * Sans paramètre {@code page} : ancien format (tableau JSON, filtres date/chainId).
     * Avec {@code page} : enveloppe paginée {items,page,size,total}. Le filtre ACL est appliqué aux items
     * de la page (limite acceptée : avec la sécurité activée, une page peut contenir moins de {@code size} éléments).
     */
    @GetMapping("/productions")
    public Object productions(@RequestParam(required = false) LocalDate date,
                              @RequestParam(required = false) Long chainId,
                              @RequestParam(required = false) Integer page,
                              @RequestParam(required = false) Integer size,
                              @RequestParam(required = false) ProductionStatus status,
                              @RequestParam(required = false) LocalDate from,
                              @RequestParam(required = false) LocalDate to,
                              @RequestParam(required = false) Long environmentId,
                              @RequestParam(required = false) String q) {
        if (page == null) {
            return filterAllowed(productionRepository.findAll().stream()
                    .filter(p -> date == null || date.equals(p.getDateProduction()))
                    .filter(p -> chainId == null || chainId.equals(p.getChain().getId()))
                    .filter(p -> environmentId == null || environmentId.equals(p.getChain().getEnvironmentId()))
                    .toList());
        }
        Pageable pageable = PageResponse.pageable(page, size,
                Sort.by(Sort.Order.desc("dateProduction"), Sort.Order.desc("id")));
        Specification<Production> spec = (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();
            if (date != null) preds.add(cb.equal(root.get("dateProduction"), date));
            if (from != null) preds.add(cb.greaterThanOrEqualTo(root.get("dateProduction"), from));
            if (to != null) preds.add(cb.lessThanOrEqualTo(root.get("dateProduction"), to));
            if (status != null) preds.add(cb.equal(root.get("status"), status));
            if (environmentId != null) preds.add(cb.equal(root.get("chain").get("environment").get("id"), environmentId));
            if (chainId != null) preds.add(cb.equal(root.get("chain").get("id"), chainId));
            if (q != null && !q.isBlank()) {
                String motif = "%" + q.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                preds.add(cb.like(cb.lower(root.get("chain").get("name")), motif, '\\'));
            }
            return cb.and(preds.toArray(new Predicate[0]));
        };
        Page<Production> result = productionRepository.findAll(spec, pageable);
        return new PageResponse<>(filterAllowed(result.getContent()), result.getNumber(), result.getSize(),
                result.getTotalElements());
    }

    /** Nombre de productions par statut pour une date de production ; tous les statuts (dont SKIPPED) sont toujours présents. */
    @GetMapping("/productions/summary")
    public Map<String, Long> summary(@RequestParam LocalDate date) {
        Map<String, Long> res = new LinkedHashMap<>();
        for (ProductionStatus st : ProductionStatus.values()) {
            res.put(st.name(), 0L);
        }
        if (auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ).tout()) {
            for (Object[] row : productionRepository.countByStatusForDate(date)) {
                res.put(((ProductionStatus) row[0]).name(), (Long) row[1]);
            }
        } else {
            // décompte restreint aux applications lisibles
            for (Production p : filterAllowed(productionRepository.findByDateProductionOrderByChainAsc(date))) {
                res.merge(p.getStatus().name(), 1L, Long::sum);
            }
        }
        return res;
    }

    private List<Production> filterAllowed(List<Production> list) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        if (lisibles.tout()) {
            return list;
        }
        return list.stream()
                .filter(p -> lisibles.permet(p.getChain()))
                .toList();
    }

    @GetMapping("/productions/{id}/runs")
    public List<Run> runs(@PathVariable Long id) {
        Production production = productionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + id));
        auth.assertDroit(production.getChain(), TypeDroit.PRODUCTION, ActionDroit.READ);
        return runRepository.findByProductionId(id);
    }

    /**
     * Variables de la production : entrées (webhook, sous-chaîne parente) puis sorties des runs DONE_OK, dans l'ordre
     * d'enregistrement. Jamais de valeur de secret (masquées avant l'enregistrement).
     */
    @GetMapping("/productions/{id}/variables")
    public List<Map<String, Object>> variables(@PathVariable Long id) {
        Production production = productionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + id));
        auth.assertDroit(production.getChain(), TypeDroit.PRODUCTION, ActionDroit.READ);
        return variables.deProduction(id).stream().map(v -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("nom", v.nom());
            m.put("valeur", v.valeur());
            m.put("source", v.source());
            m.put("runId", v.runId());
            return m;
        }).toList();
    }
}
