package com.homelab.app.repository;

import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface JobTriggerRepository extends JpaRepository<JobTrigger, Long> {

    List<JobTrigger> findByTargetTypeAndTargetId(TargetType targetType, Long targetId);

    List<JobTrigger> findByTargetId(Long targetId);

    List<JobTrigger> findByEnabledTrue();

    /**
     * Déclencheurs d'une cible, verrouillés (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction et triés
     * par id. Garantit seulement que la lecture est à jour (dont {@code lastFiredAt}) et qu'aucune autre
     * écriture sur ces lignes ne passe avant le commit ; une écriture qui attendait le verrou s'applique après.
     * Le tick n'écrase pas la conception publiée parce qu'il ne met à jour que {@code last_fired_at}
     * ({@link #markFired}), pas grâce à ce verrou.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from JobTrigger t where t.targetType = :type and t.targetId = :targetId order by t.id")
    List<JobTrigger> lockByTarget(@Param("type") TargetType type, @Param("targetId") Long targetId);

    /**
     * Marque le créneau traité par le moteur en ne touchant que {@code last_fired_at} (jamais en arrière) :
     * l'entité chargée en début de tick peut être périmée (publication concurrente), la réécrire en entier
     * annulerait en silence une modification de planification. Déclencheur supprimé entre-temps : 0 ligne.
     */
    @Modifying
    @Query("update JobTrigger t set t.lastFiredAt = :now where t.id = :id"
            + " and (t.lastFiredAt is null or t.lastFiredAt < :now)")
    int markFired(@Param("id") Long id, @Param("now") Instant now);

    /**
     * Ramène à {@code maintenant} la marque des déclencheurs de la cible qui l'ont dépassée (créneaux anticipés, annulés par une
     * publication) : les créneaux futurs seront réévalués avec la conception publiée. Ne touche que {@code last_fired_at}.
     */
    @Modifying
    @Query("update JobTrigger t set t.lastFiredAt = :maintenant where t.targetType = :type and t.targetId = :targetId"
            + " and t.lastFiredAt > :maintenant")
    int reculerMarque(@Param("type") TargetType type, @Param("targetId") Long targetId, @Param("maintenant") Instant maintenant);

    /** Cible d'un déclencheur, lue sans charger l'entité (avant de verrouiller la chaîne concernée). */
    interface Cible {
        TargetType getTargetType();

        Long getTargetId();
    }

    @Query("select t.targetType as targetType, t.targetId as targetId from JobTrigger t where t.id = :id")
    Optional<Cible> cibleDe(@Param("id") Long id);
}
