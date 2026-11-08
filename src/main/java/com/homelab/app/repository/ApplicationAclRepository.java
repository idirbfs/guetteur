package com.homelab.app.repository;

import com.homelab.app.domain.ApplicationAcl;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ApplicationAclRepository extends JpaRepository<ApplicationAcl, Long> {

    List<ApplicationAcl> findByApplicationId(Long applicationId);

    boolean existsByApplicationIdAndGroupCodeIgnoreCase(Long applicationId, String groupCode);
}
