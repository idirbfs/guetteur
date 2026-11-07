package com.homelab.app.scheduler;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Journal d'audit des actions opérateur. */
@Service
public class AuditService {

    private final AuditLogRepository repository;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public void record(String action, String target, String who, String details) {
        repository.save(new AuditLog(action, target, who, details));
    }
}
