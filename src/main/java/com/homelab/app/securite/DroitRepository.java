package com.homelab.app.securite;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DroitRepository extends JpaRepository<Droit, Long> {

    Optional<Droit> findByPorteeAndTypeAndAction(String portee, TypeDroit type, ActionDroit action);

    List<Droit> findByPortee(String portee);

    /** Renomme la portée des droits d'un environnement (changement de code) ; les profils gardent leurs droits (même ligne). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Droit d set d.portee = :nouvelle where d.environmentId = :environmentId")
    int renommerPorteeEnvironnement(@Param("environmentId") Long environmentId, @Param("nouvelle") String nouvelle);

    /**
     * Donne les droits d'une portée aux profils système à inclusion automatique (TOUT : tous ; LECTURE : les READ), sans
     * charger les collections de droits des profils (un seul INSERT ... SELECT : la création d'une application ne dépend
     * pas du nombre de droits déjà existants).
     */
    @Modifying(flushAutomatically = true)
    @Query(nativeQuery = true, value = "INSERT INTO profil_droit (profil_id, droit_id) "
            + "SELECT p.id, d.id FROM profil p CROSS JOIN droit d WHERE d.portee = :portee "
            + "AND (p.inclusion_auto = 'TOUT' OR (p.inclusion_auto = 'LECTURE' AND d.action = 'READ')) "
            + "AND NOT EXISTS (SELECT 1 FROM profil_droit x WHERE x.profil_id = p.id AND x.droit_id = d.id)")
    int inclureAuxProfilsSysteme(@Param("portee") String portee);
}
