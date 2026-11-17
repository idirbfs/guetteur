package com.homelab.app.repository;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ProductionRepository extends JpaRepository<Production, Long>, JpaSpecificationExecutor<Production> {

    List<Production> findByDateProductionOrderByChainAsc(LocalDate dateProduction);

    List<Production> findByChainIdOrderByDateProductionDesc(Long chainId);

    List<Production> findByStatusIn(List<ProductionStatus> statuses);

    boolean existsByStatusIn(List<ProductionStatus> statuses);

    /** Nombre de productions par statut (métriques). */
    @Query("select p.status, count(p) from Production p where p.status in :statuts group by p.status")
    List<Object[]> compterParStatut(@org.springframework.data.repository.query.Param("statuts") List<ProductionStatus> statuts);

    /** Productions de statut donné avec leur chaîne (une seule requête, sans lecture des chaînes une à une). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"chain"})
    @Query("select p from Production p where p.status in :statuts")
    List<Production> chargerParStatut(@org.springframework.data.repository.query.Param("statuts") List<ProductionStatus> statuts);

    List<Production> findByChainIdAndStatusIn(Long chainId, java.util.Collection<ProductionStatus> statuses);

    Optional<Production> findByChainIdAndDateProduction(Long chainId, LocalDate dateProduction);

    /** Statut d'une production, lu en base (projection scalaire : jamais servie par le cache de premier niveau). */
    @Query("select p.status from Production p where p.id = :id")
    Optional<ProductionStatus> findStatusById(@Param("id") Long id);

    /** Chaîne d'une production, en projection scalaire (ne charge pas l'entité avant son verrou). */
    @Query("select p.chain.id from Production p where p.id = :id")
    Optional<Long> findChainIdById(@Param("id") Long id);

    /**
     * Lecture avec verrou de ligne (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction :
     * sérialise les actions opérateur concurrentes sur une même production (double clic).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Production p where p.id = :id")
    Optional<Production> findByIdForUpdate(@Param("id") Long id);

    /** Nombre de productions par statut pour une date de production (group by SQL). */
    @Query("select p.status, count(p) from Production p where p.dateProduction = :date group by p.status")
    List<Object[]> countByStatusForDate(@Param("date") LocalDate date);

    /** Transition compare-and-swap (jalon 2) : 1 ligne modifiée si l'état attendu était actuel. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Production p set p.status = :target," +
           " p.startedAt = coalesce(p.startedAt, :startedAt)," +
           " p.endedAt = coalesce(:endedAt, p.endedAt)" +
           " where p.id = :id and p.status = :expected")
    int cas(@Param("id") Long id,
            @Param("expected") ProductionStatus expected,
            @Param("target") ProductionStatus target,
            @Param("startedAt") java.time.Instant startedAt,
            @Param("endedAt") java.time.Instant endedAt);

    /**
     * CAS de fin de production : comme {@link #cas}, mais seulement si aucun run de la production n'est
     * dans un des statuts {@code actifs} (non terminaux). La condition est évaluée dans la même requête :
     * une décision de fin prise sur une lecture périmée des runs (ex. un run sauté remis en WAITING par
     * un forçage entre-temps) ne clôt pas la production.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Production p set p.status = :target," +
           " p.startedAt = coalesce(p.startedAt, :startedAt)," +
           " p.endedAt = coalesce(:endedAt, p.endedAt)" +
           " where p.id = :id and p.status = :expected" +
           " and not exists (select r.id from Run r where r.production.id = :id and r.status in :actifs)")
    int casTerminal(@Param("id") Long id,
                    @Param("expected") ProductionStatus expected,
                    @Param("target") ProductionStatus target,
                    @Param("startedAt") java.time.Instant startedAt,
                    @Param("endedAt") java.time.Instant endedAt,
                    @Param("actifs") java.util.Collection<com.homelab.app.domain.RunStatus> actifs);

    /** Production en erreur par un job ERREUR_APPLICATION, lu en base (projection scalaire). */
    @Query("select p.enErreur from Production p where p.id = :id")
    Optional<Boolean> findEnErreurById(@Param("id") Long id);

    /** Marque la production en erreur (le premier message est conservé). 1 si elle vient d'être marquée. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Production p set p.enErreur = true, p.messageErreur = :message where p.id = :id and p.enErreur = false")
    int marquerEnErreur(@Param("id") Long id, @Param("message") String message);

    /** Efface la mise en erreur (reprise de la production). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Production p set p.enErreur = false, p.messageErreur = null where p.id = :id")
    int effacerErreur(@Param("id") Long id);

    /** Statut de la dernière production (date de production la plus récente) de chacune de ces chaînes : lignes {chaîne, statut}. */
    @Query("select p.chain.id, p.status from Production p where p.chain.id in :chaines and p.dateProduction = "
            + "(select max(p2.dateProduction) from Production p2 where p2.chain.id = p.chain.id)")
    List<Object[]> dernierStatutParChaine(@Param("chaines") java.util.Collection<Long> chaines);

    /**
     * Productions « ouvertes » par chaîne : lignes {chaîne, nombre de productions antérieures à {@code aujourdhui},
     * plus petite date de production}. Ouverte = statut dans {@code toujoursOuverts}, ou {@code DONE_OK} avec au moins
     * un run en échec ({@code echecs}). {@code SKIPPED} n'est jamais ouverte (n'est pas dans {@code toujoursOuverts}).
     */
    @Query("select p.chain.id, sum(case when p.dateProduction < :aujourdhui then 1 else 0 end), min(p.dateProduction) "
            + "from Production p where p.status in :toujoursOuverts "
            + "or (p.status = com.homelab.app.domain.ProductionStatus.DONE_OK and exists "
            + "(select 1 from Run r where r.production = p and r.status in :echecs)) "
            + "group by p.chain.id")
    List<Object[]> ouvertesParChaine(@Param("aujourdhui") LocalDate aujourdhui,
                                     @Param("toujoursOuverts") java.util.Collection<ProductionStatus> toujoursOuverts,
                                     @Param("echecs") java.util.Collection<com.homelab.app.domain.RunStatus> echecs);
}
