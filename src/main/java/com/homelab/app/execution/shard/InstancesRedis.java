package com.homelab.app.execution.shard;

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
                String e = brut.trim();
                int base = m.getRedisBase();
                int barre = e.indexOf('/');
                if (barre >= 0) {
                    base = entier(e.substring(barre + 1), e);
                    e = e.substring(0, barre);
                }
                int deuxPoints = e.lastIndexOf(':');
                if (deuxPoints <= 0) {
                    throw new IllegalStateException("scheduler.moteur.redis-hotes : entrée « " + brut.trim() + " » invalide (hote:port[/base] attendu).");
                }
                String hote = e.substring(0, deuxPoints);
                int port = entier(e.substring(deuxPoints + 1), brut.trim());
                String nom = hote + ":" + port + "/" + base;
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

    private static int entier(String v, String entree) {
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("scheduler.moteur.redis-hotes : entrée « " + entree + " » invalide (hote:port[/base] attendu).");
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
