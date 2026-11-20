package com.homelab.app.repository;

import com.homelab.app.domain.EngineLease;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

public interface EngineLeaseRepository extends JpaRepository<EngineLease, String> {

    /**
     * Prise/reprise du lease : l'update porte SEULEMENT si le lease est périmé
     * ou détenu par nous (atomique en SQL). L'insertion initiale est gérée par le service
     * (try/catch duplicate). Portable H2/PostgreSQL.
     * <p>
     * L'epoch (jeton de fencing) n'augmente qu'au CHANGEMENT de porteur : un renouvellement par le même porteur (tick
     * suivant, surveillance des agents, purge) le laisse intact, sinon chaque renouvellement invaliderait le tick en cours.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update EngineLease l" +
           " set l.epoch = case when l.holder = :holder then l.epoch else l.epoch + 1 end," +
           " l.holder = :holder, l.expiresAt = :expiresAt, l.updatedAt = :now" +
           " where l.leaseName = :name and (l.expiresAt < :now or l.holder = :holder)")
    int acquireOrRenew(@Param("name") String name, @Param("holder") String holder,
                       @Param("expiresAt") Instant expiresAt, @Param("now") Instant now);

    /**
     * Création initiale du lease, seulement si la ligne n'existe pas encore : jamais d'écrasement d'un porteur en place
     * (un {@code save} sur une ligne existante est un merge, donc un UPDATE inconditionnel). Une course entre deux
     * instances au tout premier démarrage se termine par une violation de clé primaire pour la perdante.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "insert into scheduler_lease (lease_name, holder, epoch, expires_at, updated_at)" +
            " select :name, :holder, 1, :expiresAt, :now" +
            " where not exists (select 1 from scheduler_lease where lease_name = :name)", nativeQuery = true)
    int creerSiAbsent(@Param("name") String name, @Param("holder") String holder,
                      @Param("expiresAt") Instant expiresAt, @Param("now") Instant now);

    Optional<EngineLease> findByLeaseName(String leaseName);

    /**
     * Fencing : 1 si le lease est toujours à {@code holder} avec l'epoch {@code epoch} (personne ne l'a pris depuis),
     * 0 sinon. L'expiration n'entre pas en compte : un lease expiré que personne n'a repris n'a laissé écrire personne.
     */
    @Query("select count(l) from EngineLease l where l.leaseName = :name and l.holder = :holder and l.epoch = :epoch")
    long porteurAvecEpoch(@Param("name") String name, @Param("holder") String holder, @Param("epoch") Long epoch);

    /** Libère le lease s'il est détenu par {@code holder} : expiré à {@code now}, repris par l'autre instance à son tick. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update EngineLease l set l.expiresAt = :now, l.updatedAt = :now"
           + " where l.leaseName = :name and l.holder = :holder and l.expiresAt > :now")
    int liberer(@Param("name") String name, @Param("holder") String holder, @Param("now") Instant now);
}
