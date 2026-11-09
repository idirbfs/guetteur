package com.homelab.app.repository;

import com.homelab.app.domain.Job;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface JobRepository extends JpaRepository<Job, Long> {

    List<Job> findByApplicationIdOrderByName(Long applicationId);

    boolean existsByApplicationIdAndNameIgnoreCase(Long applicationId, String name);

    /** Verrou de ligne sur le job (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    Optional<Job> lockById(@Param("id") Long id);
}
