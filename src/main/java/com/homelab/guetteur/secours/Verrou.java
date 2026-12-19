package com.homelab.guetteur.secours;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verrou à expiration : une seule instance travaille, l'autre attend. Si Redis est injoignable, le porteur continue
 * (mieux vaut des alertes en double que plus de supervision) ; il s'arrête quand il voit un autre porteur.
 */
public class Verrou implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Verrou.class);
    private static final String RENOUVELER = """
            local porteur = redis.call('get', KEYS[1])
            if porteur == ARGV[1] then
                redis.call('pexpire', KEYS[1], ARGV[2])
                return 1
            elseif not porteur then
                redis.call('set', KEYS[1], ARGV[1], 'PX', ARGV[2])
                return 1
            end
            return 0
            """;
    private static final String RENDRE =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) end return 0";

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connexion;
    private final String cle;
    private final String moi = UUID.randomUUID().toString();
    private final Duration duree;
    private ScheduledExecutorService gardien;
    private volatile boolean detenu;

    public Verrou(String url, String cle, Duration duree) {
        this.client = RedisClient.create(url);
        this.connexion = client.connect();
        this.cle = cle;
        this.duree = duree;
    }

    public boolean prendre() {
        detenu = "OK".equals(connexion.sync().set(cle, moi, SetArgs.Builder.nx().px(duree.toMillis())));
        return detenu;
    }

    /** Le résultat du dernier essai de prise ou de renouvellement : ce porteur tient-il le verrou ? (sans appeler Redis) */
    public boolean detenu() {
        return detenu;
    }

    /** Bloque tant qu'une autre instance travaille. */
    public void attendre() throws InterruptedException {
        boolean annonce = false;
        while (true) {
            try {
                if (prendre()) {
                    return;
                }
                if (!annonce) {
                    LOG.info("Instance de secours : une autre instance travaille, attente du verrou");
                    annonce = true;
                }
            } catch (RedisException e) {
                LOG.warn("Redis injoignable, nouvel essai : {}", e.getMessage());
            }
            Thread.sleep(duree.toMillis() / 5);
        }
    }

    /** Faux : une autre instance a pris le verrou. */
    public boolean renouveler() {
        Long garde = connexion.sync().eval(RENOUVELER, ScriptOutputType.INTEGER, new String[] {cle}, moi,
                String.valueOf(duree.toMillis()));
        detenu = garde == 1;
        return detenu;
    }

    public void garder(Runnable perdu) {
        gardien = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("verrou").factory());
        gardien.scheduleAtFixedRate(() -> {
            try {
                if (!renouveler()) {
                    gardien.shutdown();
                    perdu.run();
                }
            } catch (RuntimeException e) {
                LOG.error("Verrou non renouvelé : {}", e.getMessage());
            }
        }, 0, duree.toMillis() / 3, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        detenu = false;
        if (gardien != null) {
            gardien.shutdownNow();
        }
        try {
            connexion.sync().eval(RENDRE, ScriptOutputType.INTEGER, new String[] {cle}, moi);
        } catch (RedisException e) {
            LOG.warn("Verrou non rendu, il expirera seul : {}", e.getMessage());
        }
        connexion.close();
        client.shutdown();
    }
}
