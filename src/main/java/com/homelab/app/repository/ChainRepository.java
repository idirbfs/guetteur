package com.homelab.app.repository;

import com.homelab.app.domain.Chain;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainRepository extends JpaRepository<Chain, Long> {

    List<Chain> findByApplicationIdOrderByName(Long applicationId);

    /** Incrémente la version de conception de la chaîne (participe à la transaction englobante). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Chain c set c.version = c.version + 1 where c.id = :id")
    int bumpVersion(@Param("id") Long id);
}
