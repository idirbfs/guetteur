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

    /** Variables de plusieurs applications ou chaînes d'une même portée, en une requête (résolution par lot). */
    @Query("select v from Variable v where v.scope = :scope and v.scopeId in :ids order by v.scopeId, v.name")
    List<Variable> deLaPortee(@Param("scope") VariableScope scope, @Param("ids") java.util.Collection<Long> ids);

    /**
     * Empreintes des portées : {@code [scope, scopeId, nombre, somme des id, somme des maj_version]}. Change dès qu'une
     * variable de la portée est créée, supprimée ou modifiée (valeurs jamais lues).
     */
    @Query("select v.scope, v.scopeId, count(v), sum(v.id), sum(v.majVersion) from Variable v"
            + " where v.scope = :scope and v.scopeId in :ids group by v.scope, v.scopeId")
    List<Object[]> empreintes(@Param("scope") VariableScope scope, @Param("ids") java.util.Collection<Long> ids);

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
