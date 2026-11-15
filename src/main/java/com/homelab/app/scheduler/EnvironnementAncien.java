package com.homelab.app.scheduler;

import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ChainRepositoryParDefautImpl;
import com.homelab.app.repository.EnvironmentRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Environnement {@code _OLD_} (créé par la migration V20) : rattachement par défaut des applications, calendriers
 * et connexions créés par les écrans hérités, qui raisonnent encore sur l'ancien regroupement.
 */
@Component
public class EnvironnementAncien {

    private final EnvironmentRepository repository;

    public EnvironnementAncien(EnvironmentRepository repository) {
        this.repository = repository;
    }

    /** L'environnement {@code _OLD_}, créé s'il a été supprimé. */
    @Transactional
    public Environment get() {
        return repository.findByCode(ChainRepositoryParDefautImpl.ENVIRONNEMENT_ANCIEN).orElseGet(() -> {
            Environment e = new Environment(ChainRepositoryParDefautImpl.ENVIRONNEMENT_ANCIEN);
            e.setDescription("Applications migrées de l'ancien regroupement");
            return repository.save(e);
        });
    }
}
