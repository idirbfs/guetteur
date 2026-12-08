package com.homelab.guetteur.suivi;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;

/** La base de données : PostgreSQL, ou H2 en mémoire sans réglage (tout est alors perdu à l'arrêt). */
public final class Base implements AutoCloseable {

    private final HikariDataSource source;
    private final JdbcClient sql;

    public Base(String url, String utilisateur, String motDePasse) {
        var reglages = new HikariConfig();
        reglages.setJdbcUrl(url);
        reglages.setUsername(utilisateur);
        reglages.setPassword(motDePasse);
        reglages.setMaximumPoolSize(10);
        source = new HikariDataSource(reglages);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        sql = JdbcClient.create(source);
    }

    public static Base memoire() {
        return new Base("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    public JdbcClient sql() {
        return sql;
    }

    @Override
    public void close() {
        source.close();
    }
}
