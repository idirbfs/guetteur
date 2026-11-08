package com.homelab.app.web;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/audit", "/api/audit"})
public class AuditController {

    private final AuditLogRepository repository;
    private final AppAuth auth;

    public AuditController(AuditLogRepository repository, AppAuth auth) {
        this.repository = repository;
        this.auth = auth;
    }

    @GetMapping
    public List<AuditLog> list(@RequestParam(defaultValue = "100") int limit) {
        auth.assertOperator();
        List<AuditLog> logs = repository.findAll();
        // tri desc par ts, limité
        return logs.stream()
                .sorted((a, b) -> b.getTs().compareTo(a.getTs()))
                .limit(Math.max(1, Math.min(limit, 500)))
                .toList();
    }
}
