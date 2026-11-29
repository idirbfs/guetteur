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

    /**
     * Productions à faire avancer : RUNNING, et PENDING dont le créneau est arrivé. Une production anticipée (créée avant
     * l'instant de son créneau, {@code scheduledAt} dans le futur) n'en fait pas partie : aucun run ne peut démarrer avant l'heure.
     */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"chain"})
    @Query("select p from Production p where p.status = com.homelab.app.domain.ProductionStatus.RUNNING"
            + " or (p.status = com.homelab.app.domain.ProductionStatus.PENDING and (p.scheduledAt is null or p.scheduledAt <= :now))")
    List<Production> chargerDues(@Param("now") java.time.Instant now);

    /** {@link #chargerDues} restreint à ces productions (avancement ciblé, #148). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"chain"})
    @Query("select p from Production p where p.id in :ids and (p.status = com.homelab.app.domain.ProductionStatus.RUNNING"
            + " or (p.status = com.homelab.app.domain.ProductionStatus.PENDING and (p.scheduledAt is null or p.scheduledAt <= :now)))")
    List<Production> chargerDuesParIds(@Param("ids") java.util.Collection<Long> ids, @Param("now") java.time.Instant now);

    /**
     * État des productions de ces chaînes à ces dates (barrière des liens évaluée par lot, #148) :
     * {@code [chainId, dateProduction, occurrence, status]}.
     */
    @Query("select p.chain.id, p.dateProduction, p.occurrence, p.status from Production p"
            + " where p.chain.id in :chaines and p.dateProduction in :dates")
    List<Object[]> etatsDesSources(@Param("chaines") java.util.Collection<Long> chaines,
                                   @Param("dates") java.util.Collection<java.time.LocalDate> dates);

    /** Productions PENDING échues (créneau atteint) : à démarrer tout de suite (avancement ciblé des créneaux, #148). */
    @Query("select p.id from Production p where p.status = com.homelab.app.domain.ProductionStatus.PENDING"
            + " and (p.scheduledAt is null or p.scheduledAt <= :now)")
    List<Long> idsPendingDues(@Param("now") java.time.Instant now);

    /** Identifiants des productions à faire avancer (même critère que {@link #chargerDues}), au plus {@code page.getPageSize()}. */
    @Query("select p.id from Production p where p.status = com.homelab.app.domain.ProductionStatus.RUNNING"
            + " or (p.status = com.homelab.app.domain.ProductionStatus.PENDING and (p.scheduledAt is null or p.scheduledAt <= :now))")
    List<Long> idsDues(@Param("now") java.time.Instant now, org.springframework.data.domain.Pageable page);

    /** Productions anticipées de la chaîne : PENDING dont le créneau est encore dans le futur. */
    @Query("select p from Production p where p.chain.id = :chaineId"
            + " and p.status = com.homelab.app.domain.ProductionStatus.PENDING and p.scheduledAt > :now order by p.id")
    List<Production> anticipeesDeLaChaine(@Param("chaineId") Long chaineId, @Param("now") java.time.Instant now);

    /** Nombre de productions anticipées (jauge). */
    @Query("select count(p) from Production p where p.status = com.homelab.app.domain.ProductionStatus.PENDING"
            + " and p.scheduledAt > :now")
    long compterAnticipees(@Param("now") java.time.Instant now);

    /** Suppression ciblée d'une production restée PENDING (0 : elle a démarré ou n'existe plus). */
    @org.springframework.data.jpa.repository.Modifying
    @Query("delete from Production p where p.id = :id and p.status = com.homelab.app.domain.ProductionStatus.PENDING")
    int supprimerSiEnAttente(@Param("id") Long id);

    List<Production> findByChainIdAndStatusIn(Long chainId, java.util.Collection<ProductionStatus> statuses);

    /** Dernière occurrence (la plus élevée) de la chaîne pour la date de production. */
    Optional<Production> findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(Long chainId, LocalDate dateProduction);

    /**
     * Production de la chaîne pour la date : la dernière occurrence. Avec les occurrences cycliques il n'y a plus
     * une production unique par (chaîne, date) ; les appelants qui supposaient l'unicité obtiennent la plus récente.
     */
    default Optional<Production> findByChainIdAndDateProduction(Long chainId, LocalDate dateProduction) {
        return findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(chainId, dateProduction);
    }

    /** Occurrence exacte (liens entre applications : la fille reprend le rang de la production source). */
    Optional<Production> findByChainIdAndDateProductionAndOccurrence(Long chainId, LocalDate dateProduction, int occurrence);

    /** Production de la chaîne et de la date dont l'occurrence est la plus haute parmi celles de rang au plus {@code occurrence}. */
    Optional<Production> findFirstByChainIdAndDateProductionAndOccurrenceLessThanEqualOrderByOccurrenceDesc(
            Long chainId, LocalDate dateProduction, int occurrence);

    /** Nombre de productions de la chaîne dans l'un de ces statuts (PENDING/RUNNING : limite de productions simultanées). */
    long countByChainIdAndStatusIn(Long chainId, java.util.Collection<ProductionStatus> statuses);

    /** Dernière occurrence de chaque (chaîne, date) dans la fenêtre de dates : sert au planning. */
    @Query("select p from Production p where p.dateProduction >= :debut and p.dateProduction <= :fin "
            + "and p.occurrence = (select max(p2.occurrence) from Production p2 "
            + "where p2.chain.id = p.chain.id and p2.dateProduction = p.dateProduction)")
    List<Production> dernieresOccurrences(@Param("debut") LocalDate debut, @Param("fin") LocalDate fin);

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
            + "(select max(p2.dateProduction) from Production p2 where p2.chain.id = p.chain.id) and p.occurrence = "
            + "(select max(p3.occurrence) from Production p3 where p3.chain.id = p.chain.id and p3.dateProduction = p.dateProduction)")
    List<Object[]> dernierStatutParChaine(@Param("chaines") java.util.Collection<Long> chaines);

    /**
     * Dernière production (date de production la plus récente, puis plus grande occurrence) de chacune de ces chaînes, avec de
     * quoi la comparer à celles du magasin d'exécution : lignes {chaîne, statut, date, occurrence, id} (mode redis).
     */
    @Query("select p.chain.id, p.status, p.dateProduction, p.occurrence, p.id from Production p where p.chain.id in :chaines"
            + " and p.dateProduction = (select max(p2.dateProduction) from Production p2 where p2.chain.id = p.chain.id)"
            + " and p.occurrence = (select max(p3.occurrence) from Production p3 where p3.chain.id = p.chain.id"
            + " and p3.dateProduction = p.dateProduction)")
    List<Object[]> derniereParChaine(@Param("chaines") java.util.Collection<Long> chaines);

    /**
     * Productions « ouvertes » une à une (mêmes règles que {@link #ouvertesParChaine}) : lignes {chaîne, id, date}. Mode redis :
     * l'appelant écarte celles que le magasin d'exécution détient et additionne lui-même.
     */
    @Query("select p.chain.id, p.id, p.dateProduction from Production p where p.status in :toujoursOuverts "
            + "or (p.status = com.homelab.app.domain.ProductionStatus.DONE_OK and exists "
            + "(select 1 from Run r where r.production = p and r.status in :echecs))")
    List<Object[]> ouvertesParProduction(@Param("toujoursOuverts") java.util.Collection<ProductionStatus> toujoursOuverts,
                                         @Param("echecs") java.util.Collection<com.homelab.app.domain.RunStatus> echecs);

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

    // ------------------------------------------------------------------ suppression d'une application (#121)

    /** Productions de la chaîne, et parmi elles celles encore actives ({@code PENDING}/{@code RUNNING}). */
    @Query(value = "select count(*) from production where chain_id = :chainId", nativeQuery = true)
    long compterDeLaChaine(@Param("chainId") Long chainId);

    @Query(value = "select count(*) from production where chain_id = :chainId and status in ('PENDING', 'RUNNING')",
            nativeQuery = true)
    long compterActivesDeLaChaine(@Param("chainId") Long chainId);

    /**
     * Supprime les runs puis les productions de la chaîne. Les jetons de ressources partent par cascade ;
     * {@code production.parent_run_id} qui les désigne passe à nul. Les variables de production et les appels de
     * webhook n'ont plus de clé étrangère (V49) : l'appelant appelle d'abord {@link #supprimerVariablesDeLaChaine}
     * et {@link #detacherWebhooksDeLaChaine}. Réservé à la suppression explicite de l'historique d'une application,
     * dans sa transaction.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "delete from run where production_id in (select id from production where chain_id = :chainId)",
            nativeQuery = true)
    int supprimerLesRunsDeLaChaine(@Param("chainId") Long chainId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "delete from production where chain_id = :chainId", nativeQuery = true)
    int supprimerLesProductionsDeLaChaine(@Param("chainId") Long chainId);

    /**
     * Ce que les clés étrangères (retirées par V49) faisaient en cascade : variables d'entrée de la production
     * supprimées, appels de webhook qui la désignent détachés (production_id à nul). À appeler avant toute suppression
     * de production, dans la même transaction.
     */
    // sans flush ni clear : appelées au milieu de transactions de publication (aspect d'annulation des anticipées),
    // le contexte de persistance de l'appelant ne doit pas être vidé
    @Modifying
    @Query(value = "delete from production_variable where production_id = :id", nativeQuery = true)
    int supprimerVariablesDeLaProduction(@Param("id") Long productionId);

    @Modifying
    @Query(value = "update webhook_appel set production_id = null where production_id = :id", nativeQuery = true)
    int detacherWebhooksDeLaProduction(@Param("id") Long productionId);

    /** Même effet pour toutes les productions de la chaîne (suppression de l'historique d'une application). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "delete from production_variable where production_id in (select id from production where chain_id = :chainId)",
            nativeQuery = true)
    int supprimerVariablesDeLaChaine(@Param("chainId") Long chainId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "update webhook_appel set production_id = null where production_id in (select id from production where chain_id = :chainId)",
            nativeQuery = true)
    int detacherWebhooksDeLaChaine(@Param("chainId") Long chainId);

    @Query(value = "select count(*) from run where production_id in (select id from production where chain_id = :chainId)",
            nativeQuery = true)
    long compterLesRunsDeLaChaine(@Param("chainId") Long chainId);

    /** Productions mises en erreur par une étape « erreur d'application » (#265), hors SKIPPED. */
    @Query("select p.id from Production p where p.enErreur = true and p.status <> com.homelab.app.domain.ProductionStatus.SKIPPED")
    List<Long> enErreurApplication();

    /** Productions d'une date (plan de la journée, #267) : {@code [id, chainId, occurrence, status, scheduledAt, startedAt, endedAt]}. */
    @Query("select p.id, p.chain.id, p.occurrence, p.status, p.scheduledAt, p.startedAt, p.endedAt from Production p"
            + " where p.dateProduction = :date")
    List<Object[]> duJour(@Param("date") LocalDate date);

    /** Productions d'une période par date et statut (historique, #267) : {@code [date, status, nombre]}, ids exclus écartés. */
    @Query("select p.dateProduction, p.status, count(p) from Production p where p.dateProduction between :du and :au"
            + " and p.chain.id in :chaines and p.id not in :exclus group by p.dateProduction, p.status")
    List<Object[]> parJourEtStatut(@Param("du") LocalDate du, @Param("au") LocalDate au,
                                   @Param("chaines") java.util.Collection<Long> chaines,
                                   @Param("exclus") java.util.Collection<Long> exclus);
}
