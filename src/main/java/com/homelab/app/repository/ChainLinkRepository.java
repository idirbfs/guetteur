package com.homelab.app.repository;

import com.homelab.app.domain.ChainLink;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface ChainLinkRepository extends JpaRepository<ChainLink, Long> {

    boolean existsByFromChainIdAndToChainId(Long fromChainId, Long toChainId);

    /** Liens dont la chaîne d'arrivée est dans la liste (prédécesseurs de ces chaînes). */
    List<ChainLink> findByToChainIdIn(Collection<Long> toChainIds);

    /** Liens sortants d'une chaîne (successeurs). */
    List<ChainLink> findByFromChainId(Long fromChainId);

    /** Liens sortants de ces chaînes (réveil des dépendantes à la fin d'une production, #148). */
    List<ChainLink> findByFromChainIdIn(Collection<Long> fromChainIds);
}
