package com.homelab.app.repository;

import com.homelab.app.domain.ChainVersion;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ChainVersionRepository extends JpaRepository<ChainVersion, Long> {

    List<ChainVersion> findByChainIdOrderByNumeroDesc(Long chainId);

    Optional<ChainVersion> findByChainIdAndNumero(Long chainId, Long numero);

    void deleteByChainId(Long chainId);

    /** Métadonnées d'une version, sans l'instantané (colonne volumineuse) : pour les listes. */
    interface Resume {
        Long getNumero();

        String getWho();

        String getComment();

        String getStatus();

        Instant getCreatedAt();
    }

    /** Page de métadonnées ; le tri est celui de {@code pageable} (par numéro). */
    Page<Resume> findResumesByChainId(Long chainId, Pageable pageable);

    /** Versions publiées entre deux instants pour ces chaînes : {@code [chainId, numero, createdAt, comment]} (#267). */
    @org.springframework.data.jpa.repository.Query("select v.chainId, v.numero, v.createdAt, v.comment from ChainVersion v"
            + " where v.createdAt >= :debut and v.createdAt < :fin and v.chainId in :chaines order by v.createdAt")
    List<Object[]> publieesEntre(@org.springframework.data.repository.query.Param("debut") java.time.Instant debut,
                                 @org.springframework.data.repository.query.Param("fin") java.time.Instant fin,
                                 @org.springframework.data.repository.query.Param("chaines") java.util.Collection<Long> chaines);
}
