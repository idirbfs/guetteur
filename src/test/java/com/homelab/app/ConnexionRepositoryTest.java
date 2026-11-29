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

    private static String nom(String base) {
        return base + "-" + System.nanoTime();
    }

    @Test
    void enregistreEtRelitParNom() {
        Environment env = environnement();
        String nom = nom("prod");
        repository.saveAndFlush(connexion(env, nom));

        Connexion relue = repository.utilisablePar(nom, env.getId()).orElseThrow();
        assertThat(relue.getSecretRef()).isEqualTo("db-prod/pwd");
        assertThat(relue.getOptions()).contains("jdbc:postgresql");
        assertThat(relue.getType()).isEqualTo(ConnexionType.JDBC);
        assertThat(relue.getCreatedAt()).isNotNull();
        assertThat(relue.getPrefixeSecretHerite()).isNull();
        assertThat(repository.utilisablesPar(env.getId())).extracting(Connexion::getName).contains(nom);
        assertThat(repository.existsByName(nom)).isTrue();
    }

    @Test
    void nomUniqueGlobalement() {
        Environment a = environnement();
        Environment b = environnement();
        String nom = nom("prod");
        repository.saveAndFlush(connexion(a, nom));

        assertThatThrownBy(() -> repository.saveAndFlush(connexion(a, nom)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> repository.saveAndFlush(connexion(b, nom))) // autre environnement : refusé aussi
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** Propriétaire, partage et globale : qui peut utiliser quoi (#281). */
    @Test
    void visibiliteProprietairePartageEtGlobale() {
        Environment a = environnement();
        Environment b = environnement();
        Environment c = environnement();
        String privee = nom("privee");
        String partagee = nom("partagee");
        String globale = nom("globale");
        String partageeSansProprietaire = nom("groupe");
        repository.saveAndFlush(connexion(a, privee));
        Connexion p = connexion(a, partagee);
        p.getPartages().add(b);
        repository.saveAndFlush(p);
        repository.saveAndFlush(connexion(null, globale));
        Connexion g = connexion(null, partageeSansProprietaire);
        g.getPartages().add(b);
        repository.saveAndFlush(g);

        assertThat(repository.utilisablePar(privee, a.getId())).isPresent();
        assertThat(repository.utilisablePar(privee, b.getId())).isEmpty();
        assertThat(repository.utilisablePar(partagee, b.getId())).isPresent();
        assertThat(repository.utilisablePar(partagee, c.getId())).isEmpty();
        assertThat(repository.utilisablePar(globale, c.getId())).isPresent(); // sans propriétaire ni partage : partout
        assertThat(repository.utilisablePar(partageeSansProprietaire, b.getId())).isPresent();
        assertThat(repository.utilisablePar(partageeSansProprietaire, c.getId())).isEmpty(); // partagée : pas globale
        assertThat(repository.utilisablesPar(c.getId())).extracting(Connexion::getName)
                .contains(globale).doesNotContain(privee, partagee, partageeSansProprietaire);
    }
}
