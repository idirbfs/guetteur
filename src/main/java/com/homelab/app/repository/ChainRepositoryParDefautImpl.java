package com.homelab.app.repository;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

public class ChainRepositoryParDefautImpl implements ChainRepositoryParDefaut {

    /** Code de l'environnement des applications migrées de l'ancien regroupement. */
    public static final String ENVIRONNEMENT_ANCIEN = "_OLD_";

    @PersistenceContext
    private EntityManager em;

    @Override
    @Transactional
    public <S extends Chain> S save(S chain) {
        if (chain.getEnvironment() == null) {
            chain.setEnvironment(environnementAncien());
        }
        if (chain.getId() == null) {
            em.persist(chain);
            return chain;
        }
        return em.merge(chain);
    }

    @Override
    @Transactional
    public <S extends Chain> S saveAndFlush(S chain) {
        S saved = save(chain);
        em.flush();
        return saved;
    }

    @Override
    @Transactional
    public <S extends Chain> List<S> saveAll(Iterable<S> chains) {
        List<S> result = new ArrayList<>();
        for (S c : chains) {
            result.add(save(c));
        }
        return result;
    }

    private Environment environnementAncien() {
        List<Environment> trouves = em.createQuery("select e from Environment e where e.code = :code", Environment.class)
                .setParameter("code", ENVIRONNEMENT_ANCIEN).getResultList();
        if (!trouves.isEmpty()) {
            return trouves.get(0);
        }
        Environment e = new Environment(ENVIRONNEMENT_ANCIEN);
        e.setDescription("Applications migrées (environnement par défaut des tests et des données antérieures)");
        em.persist(e);
        return e;
    }
}
