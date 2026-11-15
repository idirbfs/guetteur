package com.homelab.app.repository;

import com.homelab.app.domain.ChainDraft;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ChainDraftRepository extends JpaRepository<ChainDraft, Long> {

    Optional<ChainDraft> findByChainIdAndOwner(Long chainId, String owner);

    /** Brouillons d'un auteur, tous chaînes confondues, du plus récent au plus ancien. */
    @Query("select d from ChainDraft d where d.owner = :owner order by d.savedAt desc, d.id desc")
    java.util.List<ChainDraft> deLAuteur(@Param("owner") String owner);

    @Modifying
    @Query("delete from ChainDraft d where d.chainId = :chainId and d.owner = :owner")
    int supprimer(@Param("chainId") Long chainId, @Param("owner") String owner);
}
