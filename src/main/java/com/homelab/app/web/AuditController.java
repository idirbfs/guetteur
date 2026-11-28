package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Tag(name = "Audit", description = "Journal d'audit")
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    private final AuditLogRepository repository;
    private final AppAuth auth;

    /** Nombre maximal d'entrées renvoyées par l'ancien format (sans {@code page}). */
    static final int LIMITE_MAX = 500;

    public AuditController(AuditLogRepository repository, AppAuth auth) {
        this.repository = repository;
        this.auth = auth;
    }

    /**
     * Sans paramètre {@code page} : ancien format (tableau JSON, paramètre {@code limit}).
     * Avec {@code page} : enveloppe paginée {items,page,size,total}, filtres {@code action} (exact),
     * {@code q} (contient, insensible à la casse, dans target/details) et {@code from}/{@code to} (sur ts, inclusifs).
     * {@code target} (égalité exacte sur la cible, ex. {@code chain 7} pour l'onglet Historique de l'éditeur)
     * s'applique dans les deux formats et se combine aux autres filtres.
     */
    @GetMapping
    public Object list(@RequestParam(defaultValue = "100") int limit,
                       @RequestParam(required = false) Integer page,
                       @RequestParam(required = false) Integer size,
                       @RequestParam(required = false) String action,
                       @RequestParam(required = false) String q,
                       @RequestParam(required = false) Instant from,
                       @RequestParam(required = false) Instant to,
                       @RequestParam(required = false) String target) {
        Specification<AuditLog> visibles = visibles();
        if (page == null) {
            // tri desc par ts et limite faits en SQL (ORDER BY … LIMIT) : jamais tout l'audit chargé en mémoire
            Specification<AuditLog> spec = vide(target) ? visibles : visibles.and(parCible(target));
            int n = Math.max(1, Math.min(limit, LIMITE_MAX));
            return repository.findBy(spec, requete -> requete
                    .sortBy(Sort.by(Sort.Order.desc("ts"), Sort.Order.desc("id")))
                    .limit(n)
                    .all());
        }
        Pageable pageable = PageResponse.pageable(page, size,
                Sort.by(Sort.Order.desc("ts"), Sort.Order.desc("id")));
        Specification<AuditLog> spec = (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();
            preds.add(visibles.toPredicate(root, query, cb));
            if (action != null && !action.isBlank()) preds.add(cb.equal(root.get("action"), action));
            if (!vide(target)) preds.add(cb.equal(root.get("target"), target));
            if (from != null) preds.add(cb.greaterThanOrEqualTo(root.get("ts"), from));
            if (to != null) preds.add(cb.lessThanOrEqualTo(root.get("ts"), to));
            if (q != null && !q.isBlank()) {
                String motif = "%" + q.trim().toLowerCase(Locale.ROOT)
                        .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                preds.add(cb.or(
                        cb.like(cb.lower(root.get("target")), motif, '\\'),
                        cb.like(cb.lower(root.<String>get("details")), motif, '\\')));
            }
            return cb.and(preds.toArray(new Predicate[0]));
        };
        Page<AuditLog> result = repository.findAll(spec, pageable);
        return PageResponse.of(result);
    }

    /**
     * Entrées visibles : celles d'un environnement où l'utilisateur a {@code AUDIT:READ} (portée {@code ENV:<code>}) ou
     * d'une application (portée {@code APP:<id de chaîne>}, colonne {@code chainId}, qui couvre la chaîne et ses
     * éléments : jobs, déclencheurs, variables…) ; celles sans environnement ni chaîne seulement avec
     * {@code GLOBAL:ADMINISTRATION:READ}. Sécurité désactivée : toutes.
     */
    private Specification<AuditLog> visibles() {
        Set<String> lisibles = auth.applicationsLisibles(TypeDroit.AUDIT);
        if (lisibles.contains("*")) {
            return (root, query, cb) -> cb.conjunction();
        }
        boolean sansPortee = auth.possedeGlobal(TypeDroit.ADMINISTRATION, ActionDroit.READ);
        Set<String> codesEnvironnement = new java.util.HashSet<>();
        Set<Long> chaines = new java.util.HashSet<>();
        for (String portee : lisibles) {
            if (portee.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                codesEnvironnement.add(portee.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length()));
            } else if (portee.startsWith(CodeDroit.PREFIXE_APPLICATION)) {
                try {
                    chaines.add(Long.parseLong(portee.substring(CodeDroit.PREFIXE_APPLICATION.length())));
                } catch (NumberFormatException e) {
                    // portée illisible : ignorée
                }
            }
        }
        return (root, query, cb) -> {
            List<Predicate> siens = new ArrayList<>();
            if (!chaines.isEmpty()) {
                siens.add(root.<Long>get("chainId").in(chaines));
            }
            if (!codesEnvironnement.isEmpty()) {
                siens.add(root.<String>get("environmentCode").in(codesEnvironnement));
            }
            if (sansPortee) {
                siens.add(cb.and(cb.isNull(root.get("environmentCode")), cb.isNull(root.get("chainId"))));
            }
            return siens.isEmpty() ? cb.disjunction() : cb.or(siens.toArray(new Predicate[0]));
        };
    }

    /** Entrées dont la cible est exactement {@code target}. */
    private static Specification<AuditLog> parCible(String target) {
        return (root, query, cb) -> cb.equal(root.get("target"), target);
    }

    private static boolean vide(String s) {
        return s == null || s.isBlank();
    }
}
