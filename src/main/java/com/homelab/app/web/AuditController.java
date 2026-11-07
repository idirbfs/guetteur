package com.homelab.app.web;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/audit")
public class AuditController {

    private final AuditLogRepository repository;

    public AuditController(AuditLogRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<AuditLog> list(@RequestParam(defaultValue = "100") int limit) {
        List<AuditLog> logs = repository.findAll();
        // tri desc par ts, limité
        return logs.stream()
                .sorted((a, b) -> b.getTs().compareTo(a.getTs()))
                .limit(Math.max(1, Math.min(limit, 500)))
                .toList();
    }
}
