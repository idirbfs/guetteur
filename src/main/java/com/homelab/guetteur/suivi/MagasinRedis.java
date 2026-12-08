package com.homelab.guetteur.suivi;

import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.util.Collection;
import java.util.Map;

/** Les états dans un « hash » Redis : un champ par hôte ou service. */
public class MagasinRedis implements Sauvegarde.Magasin, AutoCloseable {

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connexion;
    private final String cle;

    public MagasinRedis(String url, String cle) {
        this.client = RedisClient.create(url);
        this.connexion = client.connect();
        this.cle = cle;
    }

    @Override
    public Map<String, String> lire() {
        return connexion.sync().hgetall(cle);
    }

    @Override
    public void ecrire(Map<String, String> valeurs) {
        connexion.sync().hset(cle, valeurs);
    }

    @Override
    public void supprimer(Collection<String> cles) {
        connexion.sync().hdel(cle, cles.toArray(String[]::new));
    }

    @Override
    public void close() {
        connexion.close();
        client.shutdown();
    }
}
