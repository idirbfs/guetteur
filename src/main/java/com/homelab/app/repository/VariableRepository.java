package com.homelab.app.repository;

import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface VariableRepository extends JpaRepository<Variable, Long> {

    List<Variable> findByScopeAndScopeIdOrderByName(VariableScope scope, Long scopeId);

    org.springframework.data.domain.Page<Variable> findByScopeAndScopeId(VariableScope scope, Long scopeId,
                                                                          org.springframework.data.domain.Pageable pageable);

    void deleteByScopeAndScopeId(VariableScope scope, Long scopeId);

    boolean existsByScopeAndScopeIdAndName(VariableScope scope, Long scopeId, String name);

    /** Portée d'une variable, lue sans charger l'entité (avant de verrouiller la chaîne concernée). */
    interface Portee {
        VariableScope getScope();

        Long getScopeId();
    }

    @Query("select v.scope as scope, v.scopeId as scopeId from Variable v where v.id = :id")
    Optional<Portee> porteeDe(@Param("id") Long id);
}
