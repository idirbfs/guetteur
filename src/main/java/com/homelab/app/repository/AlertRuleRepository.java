package com.homelab.app.repository;

import com.homelab.app.domain.AlertRule;
import org.springframework.data.jpa.repository.JpaRepository;

/** Règles d'alerte, indexées par identifiant de chaîne. */
public interface AlertRuleRepository extends JpaRepository<AlertRule, Long> {
}
