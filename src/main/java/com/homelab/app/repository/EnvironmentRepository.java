package com.homelab.app.repository;

import com.homelab.app.domain.Environment;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EnvironmentRepository extends JpaRepository<Environment, Long> {

    java.util.Optional<Environment> findByCode(String code);
}
