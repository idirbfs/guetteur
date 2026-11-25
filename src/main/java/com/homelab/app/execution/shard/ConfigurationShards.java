package com.homelab.app.execution.shard;

import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Routeur de shards du moteur Redis (actif seulement en mode redis) et câblage du magasin : avec un seul shard le
 * {@link MagasinRedis} unique reste le bean {@code MagasinExecutions}, sans façade (comportement inchangé) ; avec
 * plusieurs, {@link MagasinShards} est construit sur les instances de {@link InstancesRedis}.
 */
@Configuration
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ConfigurationShards {

    private static final String MAGASIN_REDIS = "'${scheduler.moteur.magasin:redis}'=='redis'";

    @Bean
    public ShardRouter shardRouter(SchedulerProperties p) {
        return new ShardRouter(p.getMoteur().shards());
    }

    /**
     * Un seul shard : enregistre (ou contrôle) le nombre de shards du Redis, pour refuser un Redis utilisé avec N = 2. Redis
     * injoignable au démarrage : avertissement et nouvel essai périodique (comportement d'avant le sharding), pas d'échec.
     */
    @Bean
    @ConditionalOnExpression(MAGASIN_REDIS)
    @Conditional(ConditionNombreDeShards.UnSeul.class)
    public VerificationUnSeulShard verificationUnSeulShard(MagasinRedis magasin, SchedulerProperties p) {
        return new VerificationUnSeulShard(magasin, p);
    }

    /** Plusieurs shards : la façade, après contrôle de chaque instance (aucun repli sur moins de shards). */
    @Bean(destroyMethod = "fermer")
    @ConditionalOnExpression(MAGASIN_REDIS)
    @Conditional(ConditionNombreDeShards.Plusieurs.class)
    public MagasinShards magasinShards(SchedulerProperties p, ShardRouter router) {
        InstancesRedis instances = null;
        try {
            instances = new InstancesRedis(p);
            instances.verifier();
            return new MagasinShards(router, instances.magasins(), p.getMoteur().getRedisCoordinateur());
        } catch (RuntimeException e) {
            if (instances != null) {
                instances.fermer();
            }
            throw e;
        }
    }
}
