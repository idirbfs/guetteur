package com.homelab.app.repository;

import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface JobTriggerRepository extends JpaRepository<JobTrigger, Long> {

    List<JobTrigger> findByTargetTypeAndTargetId(TargetType targetType, Long targetId);

    List<JobTrigger> findByTargetId(Long targetId);

    List<JobTrigger> findByEnabledTrue();

    /**
     * Déclencheurs d'une cible, verrouillés (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction et triés
     * par id : la publication les relit ainsi à jour (dont {@code lastFiredAt}) et le moteur attend sa fin
     * avant d'en marquer un comme déclenché.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from JobTrigger t where t.targetType = :type and t.targetId = :targetId order by t.id")
    List<JobTrigger> lockByTarget(@Param("type") TargetType type, @Param("targetId") Long targetId);
}
