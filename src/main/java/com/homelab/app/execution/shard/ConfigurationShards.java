package com.homelab.app.execution.shard;

import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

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

    /** Un seul shard : enregistre (ou contrôle) le nombre de shards du Redis, pour refuser un Redis utilisé avec N = 2. */
    @Bean
    @ConditionalOnExpression(MAGASIN_REDIS)
    @Conditional(ConditionNombreDeShards.UnSeul.class)
    public SmartInitializingSingleton verificationUnSeulShard(MagasinRedis magasin) {
        return () -> magasin.verifierShards(1);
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

    /**
     * Les agents ne sont pas encore répartis (tâche 8) : avec plusieurs shards la remise passe par l'instance
     * coordinatrice seule, et le démarrage est refusé s'il existe des jobs AGENT.
     */
    @Bean
    @ConditionalOnExpression(MAGASIN_REDIS)
    @Conditional(ConditionNombreDeShards.Plusieurs.class)
    public MagasinAgents magasinAgentsDuCoordinateur(MagasinShards magasin) {
        return magasin.coordinateurAgents();
    }

    @Bean
    @ConditionalOnExpression(MAGASIN_REDIS)
    @Conditional(ConditionNombreDeShards.Plusieurs.class)
    public SmartInitializingSingleton refusAgentsAvecPlusieursShards(JdbcTemplate jdbc) {
        return () -> {
            Integer agents = jdbc.queryForObject("select count(*) from job where type = 'AGENT'", Integer.class);
            if (agents != null && agents > 0) {
                throw new IllegalStateException("Démarrage refusé : " + agents + " job(s) de type AGENT existent et "
                        + "scheduler.moteur.redis-hotes compte plusieurs shards ; les agents ne sont pas encore pris en "
                        + "charge avec plusieurs shards (revenir à un seul shard ou supprimer ces jobs).");
            }
        };
    }
}
