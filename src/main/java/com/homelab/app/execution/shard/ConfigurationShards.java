package com.homelab.app.execution.shard;

import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Routeur de shards du moteur Redis (actif seulement en mode redis). */
@Configuration
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ConfigurationShards {

    @Bean
    public ShardRouter shardRouter(SchedulerProperties p) {
        return new ShardRouter(p.getMoteur().shards());
    }
}
