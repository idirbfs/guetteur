package com.homelab.app.repository;

import com.homelab.app.domain.Job;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface JobRepository extends JpaRepository<Job, Long> {

    List<Job> findByApplicationIdOrderByName(Long applicationId);

    boolean existsByApplicationIdAndNameIgnoreCase(Long applicationId, String name);
}
