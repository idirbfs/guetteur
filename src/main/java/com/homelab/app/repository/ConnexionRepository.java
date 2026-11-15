package com.homelab.app.repository;

import com.homelab.app.domain.Connexion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ConnexionRepository extends JpaRepository<Connexion, Long> {

    List<Connexion> findByApplicationIdOrderByName(Long applicationId);

    List<Connexion> findByEnvironment_IdOrderByName(Long environmentId);

    Optional<Connexion> findByApplicationIdAndName(Long applicationId, String name);

    boolean existsByApplicationIdAndName(Long applicationId, String name);
}
