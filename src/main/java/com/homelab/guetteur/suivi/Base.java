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
    private final int replica;
    private final int replicas;

    public Base(String url, String utilisateur, String motDePasse) {
        this(url, utilisateur, motDePasse, 0, 1);
    }

    /**
     * @param replica ce Guetteur parmi {@code replicas} qui se partagent la base (guetteur.partage) : il n'écrit, ne lit et
     *        ne traite que ses événements et ses notifications
     */
    public Base(String url, String utilisateur, String motDePasse, int replica, int replicas) {
        this.replica = replica;
        this.replicas = replicas;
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
        return memoire(UUID.randomUUID().toString(), 0, 1);
    }

    /** Deux appels de même {@code nom} partagent la même base en mémoire, comme deux Guetteur sur un PostgreSQL. */
    public static Base memoire(String nom, int replica, int replicas) {
        return new Base("jdbc:h2:mem:" + nom + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", replica, replicas);
    }

    public int replica() {
        return replica;
    }

    public int replicas() {
        return replicas;
    }

    public JdbcClient sql() {
        return sql;
    }

    @Override
    public void close() {
        source.close();
    }
}
