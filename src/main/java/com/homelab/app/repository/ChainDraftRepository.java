package com.homelab.app.repository;

import com.homelab.app.domain.ChainDraft;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ChainDraftRepository extends JpaRepository<ChainDraft, Long> {

    Optional<ChainDraft> findByChainIdAndOwner(Long chainId, String owner);

    @Modifying
    @Query("delete from ChainDraft d where d.chainId = :chainId and d.owner = :owner")
    int supprimer(@Param("chainId") Long chainId, @Param("owner") String owner);
}
