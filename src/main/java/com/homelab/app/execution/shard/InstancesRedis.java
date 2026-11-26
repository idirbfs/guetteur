package com.homelab.app.execution.shard;

import com.homelab.app.execution.redis.EntreeRedis;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * Instances Redis du moteur : un {@link MagasinRedis} par entrée de {@code scheduler.moteur.redis-hotes}
 * ({@code hote:port[/base]}), ou l'unique magasin historique si la liste est vide. Une instance injoignable
 * fait échouer {@link #verifier()} en la nommant : jamais de repli silencieux sur moins de shards.
 */
public class InstancesRedis {

    private final List<MagasinRedis> magasins = new ArrayList<>();
    private final List<String> noms = new ArrayList<>();
    private int coordinateur;
    private int shards;

    public InstancesRedis(SchedulerProperties proprietes) {
        try {
            construire(proprietes);
        } catch (RuntimeException e) {
            magasins.forEach(MagasinRedis::fermer); // rien ne fuit si une entrée ou le coordinateur est invalide
            throw e;
        }
    }

    private void construire(SchedulerProperties proprietes) {
        SchedulerProperties.Moteur m = proprietes.getMoteur();
        this.shards = m.shards();
        if (m.getRedisHotes().isBlank()) {
            magasins.add(new MagasinRedis(proprietes));
            noms.add(m.getRedisHote().isBlank() ? "sentinelles " + m.getRedisSentinelles() : m.getRedisHote() + ":" + m.getRedisPort());
        } else {
            if (shards > 1 && !m.getRedisSentinelles().isBlank()) {
                throw new IllegalStateException("scheduler.moteur.redis-sentinelles n'est pas compatible avec plusieurs shards "
                        + "(redis-hotes) : un seul Redis par sentinelles, ou une liste d'hôtes directs.");
            }
            for (String brut : m.getRedisHotes().split(",")) {
                if (brut.isBlank()) {
                    continue;
                }
                EntreeRedis entree = EntreeRedis.lire(brut, m.getRedisBase());
                String hote = entree.hote();
                int port = entree.port();
                int base = entree.base();
                String nom = entree.nom();
                if (noms.contains(nom)) {
                    throw new IllegalStateException("scheduler.moteur.redis-hotes : l'instance « " + nom + " » est listée deux fois.");
                }
                magasins.add(new MagasinRedis(proprietes, hote, port, base));
                noms.add(nom);
            }
        }
        this.coordinateur = m.getRedisCoordinateur();
        if (coordinateur < 0 || coordinateur >= magasins.size()) {
            throw new IllegalStateException("scheduler.moteur.redis-coordinateur=" + coordinateur
                    + " hors de la liste des instances (0 à " + (magasins.size() - 1) + ").");
        }
    }

    /** Un magasin par shard, dans l'ordre de la configuration. */
    public List<MagasinRedis> magasins() {
        return List.copyOf(magasins);
    }

    public MagasinRedis coordinateur() {
        return magasins.get(coordinateur);
    }

    /**
     * Joint chaque instance puis enregistre/contrôle le nombre de shards sur chacune : refuse (en nommant l'hôte)
     * une instance injoignable ou dont la garde (position dans la liste, nombre de shards, coordinateur, version du hachage) diffère.
     */
    public void verifier() {
        for (int i = 0; i < magasins.size(); i++) {
            try {
                magasins.get(i).ping();
            } catch (RuntimeException ex) {
                throw new IllegalStateException("Instance Redis injoignable : " + noms.get(i)
                        + " ; démarrage refusé (aucun repli sur moins de shards).", ex);
            }
            magasins.get(i).verifierShards(i, shards, coordinateur);
        }
    }

    public void fermer() {
        magasins.forEach(MagasinRedis::fermer);
    }
}
