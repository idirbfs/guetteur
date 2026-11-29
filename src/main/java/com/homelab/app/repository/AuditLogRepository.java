package com.homelab.app.repository;

import com.homelab.app.domain.AuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long>, JpaSpecificationExecutor<AuditLog> {

    /** Détails (JSON) des entrées d'une cible pour les actions données, sans charger les autres colonnes. */
    @Query("select a.details from AuditLog a where a.target = :target and a.action in :actions order by a.id")
    List<String> detailsParCibleEtActions(@Param("target") String target,
                                          @Param("actions") Collection<String> actions);

    /** Auteurs des actions données sur ces cibles : {@code [target, who]}, les plus récentes en dernier. */
    @Query("select a.target, a.who from AuditLog a where a.action in :actions and a.target in :targets order by a.id")
    List<Object[]> auteurs(@Param("actions") Collection<String> actions, @Param("targets") Collection<String> targets);
}
