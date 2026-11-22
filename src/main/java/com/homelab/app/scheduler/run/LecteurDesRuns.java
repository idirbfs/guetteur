package com.homelab.app.scheduler.run;

import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Lecture des runs d'une passe d'avancement (#148). Les associations d'un run (job, étape, production, chaîne) sont toutes
 * chargées d'office : la requête d'origine les joignait sur chaque ligne (~53 runs par production, ~10 600 recherches d'index pour
 * 100 productions, 93 ms). Ici, dans UNE transaction en lecture seule : productions et chaînes, puis jobs et étapes de ces
 * chaînes (deux parcours d'index), puis les runs seuls ; Hibernate retrouve chaque association dans le contexte de persistance
 * au lieu de la relire (22 ms mesurés pour 100 productions). Lu à chaque appel : aucun cache, rien de périmé.
 */
@Component
public class LecteurDesRuns {

    @PersistenceContext
    private EntityManager em;

    /** Runs de ces productions, triés par id, associations chargées ; entités détachées au retour (comme avant). */
    @Transactional(readOnly = true)
    public List<Run> lire(Collection<Long> productionIds) {
        if (productionIds.isEmpty()) {
            return List.of();
        }
        List<Production> productions = em.createQuery(
                        "select p from Production p join fetch p.chain c join fetch c.environment where p.id in :ids", Production.class)
                .setParameter("ids", productionIds).getResultList();
        Set<Long> chaines = productions.stream().map(p -> p.getChain().getId()).collect(Collectors.toSet());
        if (!chaines.isEmpty()) {
            // un run peut désigner le job d'une autre chaîne (job partagé d'avant V43) : relu à part par Hibernate, résultat identique
            em.createQuery("select j from Job j where j.chainId in :c", Job.class).setParameter("c", chaines).getResultList();
            em.createQuery("select s from ChainStep s where s.chain.id in :c", ChainStep.class).setParameter("c", chaines)
                    .getResultList();
        }
        return em.createQuery("select r from Run r where r.production.id in :ids order by r.id", Run.class)
                .setParameter("ids", productionIds).getResultList();
    }
}
