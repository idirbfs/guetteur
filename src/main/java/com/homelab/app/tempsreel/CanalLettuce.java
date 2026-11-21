package com.homelab.app.tempsreel;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Transport Redis du relais temps réel (#152), par Lettuce : une connexion pour publier, une pour l'abonnement. Lettuce
 * se reconnecte et se réabonne seul après une coupure. Aucune connexion au démarrage n'est bloquante : tant que Redis
 * ne répond pas, {@link #connecte()} est faux et le relais se replie sur l'outbox. Le mot de passe n'est jamais journalisé.
 */
@Component
@ConditionalOnProperty(name = "scheduler.realtime.relais", havingValue = "redis")
class CanalLettuce implements CanalRepliques {

    private static final Logger log = LoggerFactory.getLogger(CanalLettuce.class);

    private final TempsReelProperties proprietes;
    private final RedisClient client;
    private volatile StatefulRedisConnection<String, String> publication;
    private volatile StatefulRedisPubSubConnection<String, String> abonnement;
    private volatile Consumer<String> recepteur;
    /** Après un échec de connexion, pas de nouvel essai avant cet instant (ms) : un Redis absent ne ralentit pas la diffusion. */
    private volatile long prochainEssaiMs;
    static final long PAUSE_APRES_ECHEC_MS = 5000;

    CanalLettuce(TempsReelProperties proprietes) {
        this.proprietes = proprietes;
        if (proprietes.getRedisHote() == null || proprietes.getRedisHote().isBlank()) {
            throw new IllegalStateException("scheduler.realtime.relais=redis exige scheduler.realtime.redis-hote");
        }
        RedisURI.Builder uri = RedisURI.builder().withHost(proprietes.getRedisHote()).withPort(proprietes.getRedisPort())
                .withDatabase(proprietes.getRedisBase()).withTimeout(Duration.ofMillis(proprietes.getRedisDelaiMs()));
        if (!proprietes.getRedisMotDePasse().isEmpty()) {
            uri.withPassword(proprietes.getRedisMotDePasse().toCharArray());
        }
        this.client = RedisClient.create(uri.build());
        this.client.setOptions(ClientOptions.builder().autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .timeoutOptions(TimeoutOptions.enabled(Duration.ofMillis(proprietes.getRedisDelaiMs()))).build());
    }

    /** Ouvre les connexions si elles ne le sont pas ; vrai si la publication est possible. Ne lève jamais. */
    private synchronized boolean ouvrir() {
        StatefulRedisConnection<String, String> p = publication;
        if (p != null && p.isOpen() && (abonnement != null || recepteur == null)) {
            return true;
        }
        if (System.currentTimeMillis() < prochainEssaiMs) {
            return false;
        }
        try {
            if (publication == null) {
                publication = client.connect();
                log.info("Relais temps réel : connecté à Redis {}:{}", proprietes.getRedisHote(), proprietes.getRedisPort());
            }
            if (abonnement == null && recepteur != null) {
                StatefulRedisPubSubConnection<String, String> a = client.connectPubSub();
                a.addListener(new RedisPubSubAdapter<>() {
                    @Override
                    public void message(String canal, String message) {
                        Consumer<String> r = recepteur;
                        if (r != null) {
                            r.accept(message);
                        }
                    }
                });
                a.sync().subscribe(proprietes.getRedisCanal());
                abonnement = a;
            }
            return publication.isOpen();
        } catch (RuntimeException e) {
            prochainEssaiMs = System.currentTimeMillis() + PAUSE_APRES_ECHEC_MS;
            log.warn("Relais temps réel : Redis injoignable ({}), repli sur l'outbox", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean publier(String message) {
        if (!ouvrir()) {
            return false;
        }
        try {
            publication.async().publish(proprietes.getRedisCanal(), message)
                    .get(proprietes.getRedisDelaiMs(), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.debug("Relais temps réel : publication Redis en échec ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void abonner(Consumer<String> recepteur) {
        this.recepteur = recepteur;
        ouvrir();
    }

    @Override
    public boolean connecte() {
        return ouvrir();
    }

    @Override
    public synchronized void fermer() {
        try {
            if (abonnement != null) {
                abonnement.close();
            }
            if (publication != null) {
                publication.close();
            }
        } finally {
            client.shutdown(Duration.ZERO, Duration.ofSeconds(2));
        }
    }
}
