package com.homelab.app.execution.shard;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Conditions sur le nombre de shards, lu comme {@code SchedulerProperties.Moteur#shards()} (entrées non vides de
 * {@code scheduler.moteur.redis-hotes}, liaison relâchée : variable d'environnement comprise).
 */
public final class ConditionNombreDeShards {

    private ConditionNombreDeShards() {
    }

    static int shards(ConditionContext contexte) {
        String hotes = Binder.get(contexte.getEnvironment()).bind("scheduler.moteur.redis-hotes", String.class).orElse("");
        return (int) java.util.Arrays.stream(hotes.split(",")).filter(h -> !h.isBlank()).count();
    }

    /** Un seul shard (liste vide ou une entrée) : le {@code MagasinRedis} unique, sans façade. */
    public static final class UnSeul implements Condition {
        @Override
        public boolean matches(ConditionContext contexte, AnnotatedTypeMetadata metadata) {
            return shards(contexte) <= 1;
        }
    }

    /** Plusieurs shards : la façade {@code MagasinShards}. */
    public static final class Plusieurs implements Condition {
        @Override
        public boolean matches(ConditionContext contexte, AnnotatedTypeMetadata metadata) {
            return shards(contexte) > 1;
        }
    }
}
