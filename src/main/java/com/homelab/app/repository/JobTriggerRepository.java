package com.homelab.app.repository;

import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface JobTriggerRepository extends JpaRepository<JobTrigger, Long> {

    List<JobTrigger> findByTargetTypeAndTargetId(TargetType targetType, Long targetId);

    List<JobTrigger> findByTargetId(Long targetId);

    List<JobTrigger> findByEnabledTrue();
}
