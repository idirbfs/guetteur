package com.homelab.app.repository;

import com.homelab.app.domain.EngineLease;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

public interface EngineLeaseRepository extends JpaRepository<EngineLease, String> {

    /**
     * Prise/reprise du lease : l'update porte SEULEMENT si le lease est périmé
     * ou détenu par nous (atomique en SQL). L'insertion initiale est gérée par le service
     * (try/catch duplicate). Portable H2/PostgreSQL.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update EngineLease l" +
           " set l.holder = :holder, l.epoch = l.epoch + 1, l.expiresAt = :expiresAt, l.updatedAt = :now" +
           " where l.leaseName = :name and (l.expiresAt < :now or l.holder = :holder)")
    int acquireOrRenew(@Param("name") String name, @Param("holder") String holder,
                       @Param("expiresAt") Instant expiresAt, @Param("now") Instant now);

    Optional<EngineLease> findByLeaseName(String leaseName);
}
