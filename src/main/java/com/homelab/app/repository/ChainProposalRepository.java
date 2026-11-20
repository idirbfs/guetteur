package com.homelab.app.repository;

import com.homelab.app.domain.ChainProposal;
import com.homelab.app.domain.ChainProposal.Statut;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainProposalRepository extends JpaRepository<ChainProposal, Long> {

    List<ChainProposal> findByChainIdOrderByCreatedAtDescIdDesc(Long chainId);

    List<ChainProposal> findByChainIdAndAuthorAndStatus(Long chainId, String author, Statut status);

    /** Propositions dans ce statut, les plus récentes d'abord (le filtre par droit est fait par le service). */
    List<ChainProposal> findByStatusOrderByCreatedAtDescIdDesc(Statut statut);
}
