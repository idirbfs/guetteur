package com.homelab.app.securite;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface DroitRepository extends JpaRepository<Droit, Long> {

    Optional<Droit> findByPorteeAndTypeAndAction(String portee, TypeDroit type, ActionDroit action);
}
