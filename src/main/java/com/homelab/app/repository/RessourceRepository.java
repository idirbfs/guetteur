package com.homelab.app.repository;

import com.homelab.app.domain.Ressource;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RessourceRepository extends JpaRepository<Ressource, Long> {

    List<Ressource> findByEnvironment_IdOrderByName(Long environmentId);

    boolean existsByEnvironment_IdAndNameIgnoreCase(Long environmentId, String name);

    Optional<Ressource> findByEnvironment_IdAndNameIgnoreCase(Long environmentId, String name);

    /**
     * Verrou de ligne des ressources, par id croissant : ordre d'acquisition unique pour tous (aucun interblocage), et
     * exclusion entre fils et entre répliques le temps de la transaction d'acquisition.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Ressource r where r.id in :ids order by r.id")
    List<Ressource> verrouiller(@Param("ids") Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Ressource r where r.id = :id")
    Optional<Ressource> lockById(@Param("id") Long id);
}
