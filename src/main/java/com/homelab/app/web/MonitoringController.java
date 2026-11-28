package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(name = "Productions", description = "Productions et leurs runs")
@RestController
@RequestMapping("/api/v1")
public class MonitoringController {

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final AppAuth auth;
    private final com.homelab.app.scheduler.VariableService variables;
    private final com.homelab.app.execution.lecture.LecteurExecutions lecteur;

    public MonitoringController(ProductionRepository productionRepository, RunRepository runRepository, AppAuth auth,
                                com.homelab.app.scheduler.VariableService variables,
                                com.homelab.app.execution.lecture.LecteurExecutions lecteur) {
        this.lecteur = lecteur;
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
            List<Production> toutes = productionRepository.findAll();
            if (lecteur.actif()) {
                toutes = fusionnerAvecLeMagasin(toutes, chainId);
            }
            return filterAllowed(toutes.stream()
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
        if (lecteur.actif()) {
            return pageAvecLeMagasin(spec, pageable, page, date, from, to, status, environmentId, chainId, q);
        }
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
        if (lecteur.actif()) {
            for (Production p : filterAllowed(fusionnerAvecLeMagasin(productionRepository.findByDateProductionOrderByChainAsc(date), null))) {
                if (date.equals(p.getDateProduction())) {
                    res.merge(p.getStatus().name(), 1L, Long::sum);
                }
            }
        } else if (auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ).tout()) {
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

    /** Mode redis : productions du magasin (elles masquent celles de l'archive de même id), triées par id ; chaîne supprimée = cachée. */
    private List<Production> fusionnerAvecLeMagasin(List<Production> archive, Long chainId) {
        List<Production> magasin = lecteur.productions(chainId == null ? Set.of() : Set.of(chainId)).stream()
                .filter(v -> v.chaine() != null).map(lecteur::entite).toList();
        Set<Long> ids = new java.util.HashSet<>();
        magasin.forEach(p -> ids.add(p.getId()));
        List<Production> res = new ArrayList<>(archive.stream().filter(p -> !ids.contains(p.getId())).toList());
        res.addAll(magasin);
        res.sort(java.util.Comparator.comparing(Production::getId));
        return res;
    }

    /** Mode redis : page fusionnée (date desc, id desc) de l'archive (filtrée par la spécification) et du magasin. */
    private Object pageAvecLeMagasin(Specification<Production> spec, Pageable pageable, int page, LocalDate date, LocalDate from,
                                     LocalDate to, ProductionStatus status, Long environmentId, Long chainId, String q) {
        String motif = q == null || q.isBlank() ? null : q.trim().toLowerCase(Locale.ROOT);
        List<Production> magasin = fusionnerAvecLeMagasin(List.of(), chainId).stream()
                .filter(p -> date == null || date.equals(p.getDateProduction()))
                .filter(p -> from == null || !p.getDateProduction().isBefore(from))
                .filter(p -> to == null || !p.getDateProduction().isAfter(to))
                .filter(p -> status == null || status == p.getStatus())
                .filter(p -> environmentId == null || environmentId.equals(p.getChain().getEnvironmentId()))
                .filter(p -> motif == null || p.getChain().getName().toLowerCase(Locale.ROOT).contains(motif))
                .toList();
        Set<Long> ids = new java.util.HashSet<>(lecteur.productions(chainId == null ? Set.of() : Set.of(chainId)).stream()
                .map(com.homelab.app.execution.lecture.ProductionVue::id).toList());
        Specification<Production> horsMagasin = ids.isEmpty() ? spec
                : spec.and((root, query, cb) -> cb.not(root.get("id").in(ids)));
        int jusqua = (pageable.getPageNumber() + 1) * pageable.getPageSize();
        Page<Production> archive = productionRepository.findAll(horsMagasin,
                org.springframework.data.domain.PageRequest.of(0, jusqua, pageable.getSort()));
        List<Production> tous = new ArrayList<>(archive.getContent());
        tous.addAll(magasin);
        tous.sort(java.util.Comparator.comparing(Production::getDateProduction).reversed()
                .thenComparing(java.util.Comparator.comparing(Production::getId).reversed()));
        int debut = Math.min(tous.size(), pageable.getPageNumber() * pageable.getPageSize());
        List<Production> tranche = tous.subList(debut, Math.min(tous.size(), jusqua));
        return new PageResponse<>(filterAllowed(tranche), pageable.getPageNumber(), pageable.getPageSize(),
                archive.getTotalElements() + magasin.size());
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
        if (lecteur.actif()) {
            var vue = lecteur.production(id).filter(v -> v.chaine() != null);
            if (vue.isPresent()) {
                auth.assertDroit(lecteur.entite(vue.get()).getChain(), TypeDroit.PRODUCTION, ActionDroit.READ);
                return lecteur.entitesDesRuns(vue.get());
            }
        }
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
