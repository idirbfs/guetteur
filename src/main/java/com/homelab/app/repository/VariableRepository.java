package com.homelab.app.repository;

import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface VariableRepository extends JpaRepository<Variable, Long> {

    List<Variable> findByScopeAndScopeIdOrderByName(VariableScope scope, Long scopeId);

    void deleteByScopeAndScopeId(VariableScope scope, Long scopeId);

    boolean existsByScopeAndScopeIdAndName(VariableScope scope, Long scopeId, String name);
}
