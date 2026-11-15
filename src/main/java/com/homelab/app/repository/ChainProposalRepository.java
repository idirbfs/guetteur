package com.homelab.app.repository;

import com.homelab.app.domain.ChainProposal;
import com.homelab.app.domain.ChainProposal.Statut;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface ChainProposalRepository extends JpaRepository<ChainProposal, Long> {

    List<ChainProposal> findByChainIdOrderByCreatedAtDescIdDesc(Long chainId);

    List<ChainProposal> findByChainIdAndAuthorAndStatus(Long chainId, String author, Statut status);

    /** Propositions en attente des chaînes des applications données (codes) ; toutes si {@code toutes}. */
    @Query("select p from ChainProposal p, Chain c where c.id = p.chainId and p.status = :statut "
            + "and (:toutes = true or c.application.code in :codes) order by p.createdAt desc, p.id desc")
    List<ChainProposal> enAttente(@Param("statut") Statut statut, @Param("toutes") boolean toutes,
                                  @Param("codes") Collection<String> codes);
}
