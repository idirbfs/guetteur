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
    /** Hôtes de ce Guetteur quand les hôtes passent d'un réplica à l'autre (répartition dynamique) ; sinon {@code null}. */
    private volatile String[] hotes;

    public Base(String url, String utilisateur, String motDePasse) {
        this(url, utilisateur, motDePasse, 0, 1);
    }

    /**
     * @param replica ce Guetteur parmi {@code replicas} qui se partagent la base (guetteur.partage) : il n'écrit, ne lit et
     *        ne traite que ses événements et ses notifications
     */
    public Base(String url, String utilisateur, String motDePasse, int replica, int replicas) {
        this(url, utilisateur, motDePasse, replica, replicas, 10);
    }

    /** @param connexionsMax taille maximale du pool de connexions : au moins le nombre de retours de contrôle parallèles */
    public Base(String url, String utilisateur, String motDePasse, int replica, int replicas, int connexionsMax) {
        this.replica = replica;
        this.replicas = replicas;
        var reglages = new HikariConfig();
        reglages.setJdbcUrl(url);
        reglages.setUsername(utilisateur);
        reglages.setPassword(motDePasse);
        reglages.setMaximumPoolSize(connexionsMax);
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

    /**
     * Répartition dynamique : un hôte change de réplica, son historique et ses notifications doivent le suivre. Le réplica
     * qui a écrit une ligne ne dit plus à qui elle est : l'hôte, si. Seuls les événements sans hôte (commandes
     * externes) restent à celui qui les a écrits.
     */
    public Base limiterAuxHotes(java.util.Collection<String> hotes) {
        this.hotes = hotes.toArray(String[]::new);
        return this;
    }

    public boolean parHote() {
        return hotes != null;
    }

    /** Le tableau passé aux requêtes {@code hote = any(?)} ; vide hors répartition dynamique. */
    public String[] hotes() {
        return hotes == null ? new String[0] : hotes;
    }

    public JdbcClient sql() {
        return sql;
    }

    @Override
    public void close() {
        source.close();
    }
}
