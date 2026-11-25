package com.homelab.app.execution.shard;

import com.homelab.app.execution.redis.MagasinRedis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Relais sortant de la barrière des liens entre shards (spec 5.5). À la clôture d'une production du shard S_A, les
 * productions dépendantes d'un AUTRE shard sont déposées par le script de clôture dans {@code aNotifier} de S_A. Ce relais
 * les livre : {@code reinscrire} sur le shard de la dépendante (idempotent), PUIS acquittement sur S_A. Au moins une fois :
 * un arrêt avant l'acquittement redélivre la notification, sans effet double (la réinscription ne repousse jamais une
 * évaluation plus proche).
 */
public class RelaisBarriere {

    private static final Logger LOG = LoggerFactory.getLogger(RelaisBarriere.class);
    private final MagasinShards magasin;
    private final Supplier<Instant> maintenant;
    private final int lot;

    /** Lot par défaut ({@code scheduler.moteur.relais-barriere-lot}). */
    public RelaisBarriere(MagasinShards magasin, Supplier<Instant> maintenant) {
        this(magasin, maintenant, 200);
    }

    public RelaisBarriere(MagasinShards magasin, Supplier<Instant> maintenant, int lot) {
        this.magasin = magasin;
        this.maintenant = maintenant;
        this.lot = Math.max(1, lot);
    }

    /** Livre les notifications de tous les shards ; renvoie le nombre livré. */
    public int cycle() {
        int livrees = 0;
        for (int i = 0; i < magasin.nombreDeShards(); i++) {
            livrees += cycle(i);
        }
        return livrees;
    }

    /** Livre les notifications sortantes du shard {@code shard}. */
    public int cycle(int shard) {
        MagasinRedis source = (MagasinRedis) magasin.pourShard(shard);
        int livrees = 0;
        for (Map.Entry<Long, Long> n : source.notificationsAvecCompteur(lot).entrySet()) {
            long productionId = n.getKey();
            try {
                magasin.reinscrire(productionId, maintenant.get());
                // conditionnel : une clôture survenue depuis la lecture a incrémenté le compteur, la notification reste
                if (source.acquitterNotification(productionId, n.getValue())) {
                    livrees++;
                }
            } catch (RuntimeException e) {
                LOG.warn("Notification de la production {} non livrée (redélivrée au cycle suivant) : {}", productionId, e.toString());
            }
        }
        return livrees;
    }
}
