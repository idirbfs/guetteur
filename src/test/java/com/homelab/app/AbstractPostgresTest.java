package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;

/**
 * Base des tests qui exigent un vrai PostgreSQL (verrous, plages de dates, migrations).
 * Un PostgreSQL embarqué (zonky, sans Docker) démarre une seule fois pour la JVM de test ;
 * Flyway y rejoue toutes les migrations. Postgres refuse de tourner en root : en CI,
 * le Dockerfile exécute les tests avec un utilisateur non privilégié.
 */
@SpringBootTest
public abstract class AbstractPostgresTest {

    private static final EmbeddedPostgres POSTGRES = demarrer();

    private static EmbeddedPostgres demarrer() {
        try {
            return EmbeddedPostgres.builder().start();
        } catch (IOException e) {
            throw new IllegalStateException("Impossible de démarrer le PostgreSQL embarqué", e);
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        // Un verrou qui ne se libère pas échoue au bout de 5 s au lieu de bloquer le test indéfiniment
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET lock_timeout = '5s'");
    }
}
