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
    public Map<String, String> lire(Collection<String> cles) {
        var resultat = new java.util.HashMap<String, String>();
        var liste = java.util.List.copyOf(cles);
        // par lots : une seule commande de dizaines de milliers de champs bloque Redis pour tout le monde
        for (int i = 0; i < liste.size(); i += 1000) {
            var lot = liste.subList(i, Math.min(liste.size(), i + 1000)).toArray(String[]::new);
            connexion.sync().hmget(cle, lot).forEach(kv -> {
                if (kv.hasValue()) {
                    resultat.put(kv.getKey(), kv.getValue());
                }
            });
        }
        return resultat;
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
