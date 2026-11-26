package com.homelab.app.execution.shard;

import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Garde du nombre de shards avec un seul Redis. Comportement d'avant le sharding conservé : un Redis injoignable au démarrage
 * ne fait pas échouer le contexte (le pod reste en vie, les cycles journalisent leurs erreurs) ; la garde est alors retentée
 * périodiquement jusqu'à son enregistrement. Seule une valeur présente ET différente refuse le démarrage.
 */
public class VerificationUnSeulShard implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(VerificationUnSeulShard.class);

    private final Runnable verification;
    private final long periodeMs;
    private ScheduledExecutorService fil;

    public VerificationUnSeulShard(MagasinRedis magasin, SchedulerProperties proprietes) {
        this(() -> magasin.verifierShards(1), Math.max(1000, proprietes.getMoteur().getInstanceTtlS() * 1000L / 3));
    }

    VerificationUnSeulShard(Runnable verification, long periodeMs) {
        this.verification = verification;
        this.periodeMs = periodeMs;
    }

    @Override
    public void afterSingletonsInstantiated() {
        try {
            verification.run();
        } catch (MagasinRedis.ShardsIncoherents e) {
            throw e; // valeur présente et différente : refus
        } catch (RuntimeException e) {
            log.warn("Garde du nombre de shards non vérifiée (Redis injoignable : {}), retentée toutes les {} ms", e.toString(), periodeMs);
            retenter();
        }
    }

    private synchronized void retenter() {
        fil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "moteur-redis-garde-shards");
            t.setDaemon(true);
            return t;
        });
        fil.scheduleWithFixedDelay(() -> {
            try {
                verification.run();
                log.info("Garde du nombre de shards enregistrée");
                arreter();
            } catch (MagasinRedis.ShardsIncoherents e) {
                log.error("Garde du nombre de shards : {}", e.getMessage()); // le contexte tourne déjà : refus signalé, jamais silencieux
            } catch (RuntimeException e) {
                log.debug("Garde du nombre de shards toujours non vérifiable : {}", e.toString());
            }
        }, periodeMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void arreter() {
        if (fil != null) {
            fil.shutdown();
            fil = null;
        }
    }

    @Override
    public void destroy() {
        arreter();
    }
}
