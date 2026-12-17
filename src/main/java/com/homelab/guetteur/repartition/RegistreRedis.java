package com.homelab.guetteur.repartition;

import com.homelab.guetteur.secours.Verrou;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Le registre dans Redis : {@code <préfixe>:membre:<indice>} (clé à expiration, un battement), {@code <préfixe>:chef}
 * (le {@link Verrou}), {@code <préfixe>:affectation} (JSON) et {@code <préfixe>:generation} (son numéro, lu à chaque
 * battement à la place de l'affectation, qui peut peser plusieurs mégaoctets).
 */
public class RegistreRedis implements Registre {

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connexion;
    private final String prefixe;
    private final Duration presence;
    private final Verrou verrou;

    public RegistreRedis(String url, String prefixe, Duration presence) {
        this.client = RedisClient.create(url);
        this.connexion = client.connect();
        this.prefixe = prefixe;
        this.presence = presence;
        this.verrou = new Verrou(url, prefixe + ":chef", presence);
    }

    @Override
    public void annoncer(int indice) {
        connexion.sync().psetex(prefixe + ":membre:" + indice, presence.toMillis(), "1");
    }

    @Override
    public List<Integer> vivants() {
        String debut = prefixe + ":membre:";
        return connexion.sync().keys(debut + "*").stream().map(k -> Integer.parseInt(k.substring(debut.length())))
                .sorted().toList();
    }

    @Override
    public boolean chef() {
        return verrou.renouveler();
    }

    @Override
    public long generation() {
        String valeur = connexion.sync().get(prefixe + ":generation");
        return valeur == null ? 0 : Long.parseLong(valeur);
    }

    @Override
    public Optional<Affectation> lire() {
        String json = connexion.sync().get(prefixe + ":affectation");
        return json == null ? Optional.empty() : Optional.of(JsonMapper.shared().readValue(json, Affectation.class));
    }

    @Override
    public void publier(Affectation affectation) {
        var commandes = connexion.sync();
        commandes.set(prefixe + ":affectation", JsonMapper.shared().writeValueAsString(affectation));
        commandes.set(prefixe + ":generation", String.valueOf(affectation.generation()));
    }

    @Override
    public void acquitter(long generation, int indice) {
        connexion.sync().set(prefixe + ":ack:" + indice, String.valueOf(generation));
    }

    @Override
    public java.util.Set<Integer> acquittes(long generation) {
        String debut = prefixe + ":ack:";
        var acquittes = new java.util.HashSet<Integer>();
        for (String cle : connexion.sync().keys(debut + "*")) {
            String valeur = connexion.sync().get(cle);
            if (valeur != null && Long.parseLong(valeur) >= generation) {
                acquittes.add(Integer.parseInt(cle.substring(debut.length())));
            }
        }
        return acquittes;
    }

    @Override
    public void close() {
        verrou.close();
        connexion.close();
        client.shutdown();
    }
}
