package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Persistance des connexions : relecture par application et nom, unicité du nom par application. */
@SpringBootTest
class ConnexionRepositoryTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository repository;

    private Application application() {
        Application app = new Application();
        app.setCode("CNX" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App connexions");
        return applicationRepository.save(app);
    }

    private Connexion connexion(Application app, String nom) {
        Connexion c = new Connexion();
        c.setApplication(app);
        c.setName(nom);
        c.setType(ConnexionType.JDBC);
        c.setUsername("scheduler");
        c.setSecretRef("db-prod/pwd");
        c.setOptions("{\"url\":\"jdbc:postgresql://h:5432/b\"}");
        return c;
    }

    @Test
    void enregistreEtRelitParApplicationEtNom() {
        Application app = application();
        repository.saveAndFlush(connexion(app, "prod"));

        Connexion relue = repository.findByApplicationIdAndName(app.getId(), "prod").orElseThrow();
        assertThat(relue.getSecretRef()).isEqualTo("db-prod/pwd");
        assertThat(relue.getOptions()).contains("jdbc:postgresql");
        assertThat(relue.getType()).isEqualTo(ConnexionType.JDBC);
        assertThat(relue.getCreatedAt()).isNotNull();
        assertThat(repository.findByApplicationIdOrderByName(app.getId())).hasSize(1);
        assertThat(repository.existsByApplicationIdAndName(app.getId(), "prod")).isTrue();
    }

    @Test
    void nomUniqueParApplication() {
        Application a = application();
        Application b = application();
        repository.saveAndFlush(connexion(a, "prod"));

        assertThatThrownBy(() -> repository.saveAndFlush(connexion(a, "prod")))
                .isInstanceOf(DataIntegrityViolationException.class);
        repository.saveAndFlush(connexion(b, "prod")); // autre application : accepté
    }
}
