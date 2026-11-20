package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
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

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired ConnexionRepository repository;

    private Environment environnement() {
        return envRepoD.save(new Environment("CNX" + SEQ.incrementAndGet() + "_" + System.nanoTime()));
    }

    private Connexion connexion(Environment env, String nom) {
        Connexion c = new Connexion();
        c.setEnvironment(env);
        c.setName(nom);
        c.setType(ConnexionType.JDBC);
        c.setUsername("scheduler");
        c.setSecretRef("db-prod/pwd");
        c.setOptions("{\"url\":\"jdbc:postgresql://h:5432/b\"}");
        return c;
    }

    @Test
    void enregistreEtRelitParEnvironnementEtNom() {
        Environment env = environnement();
        repository.saveAndFlush(connexion(env, "prod"));

        Connexion relue = repository.findByEnvironment_IdAndName(env.getId(), "prod").orElseThrow();
        assertThat(relue.getSecretRef()).isEqualTo("db-prod/pwd");
        assertThat(relue.getOptions()).contains("jdbc:postgresql");
        assertThat(relue.getType()).isEqualTo(ConnexionType.JDBC);
        assertThat(relue.getCreatedAt()).isNotNull();
        assertThat(relue.getPrefixeSecretHerite()).isNull();
        assertThat(repository.findByEnvironment_IdOrderByName(env.getId())).hasSize(1);
        assertThat(repository.existsByEnvironment_IdAndName(env.getId(), "prod")).isTrue();
    }

    @Test
    void nomUniqueParEnvironnement() {
        Environment a = environnement();
        Environment b = environnement();
        repository.saveAndFlush(connexion(a, "prod"));

        assertThatThrownBy(() -> repository.saveAndFlush(connexion(a, "prod")))
                .isInstanceOf(DataIntegrityViolationException.class);
        repository.saveAndFlush(connexion(b, "prod")); // autre environnement : accepté
    }
}
