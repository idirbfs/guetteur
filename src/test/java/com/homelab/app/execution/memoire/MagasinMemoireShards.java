package com.homelab.app.execution.memoire;

import com.homelab.app.execution.MagasinExecutions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * Double de test : une façade à N shards faite de N {@link MagasinMemoire} indépendants. {@code nombreDeShards} et
 * {@code pourShard} sont ceux d'un vrai magasin shardé ; toute autre méthode est envoyée au shard qui détient la production
 * désignée par son premier argument numérique (shard 0 à défaut). Suffit pour les tests des boucles par shard, pas un
 * remplaçant de {@code MagasinShards}.
 */
public final class MagasinMemoireShards {

    private MagasinMemoireShards() {
    }

    public static MagasinExecutions creer(MagasinExecutions... shards) {
        return (MagasinExecutions) Proxy.newProxyInstance(MagasinExecutions.class.getClassLoader(),
                new Class<?>[]{MagasinExecutions.class}, (proxy, methode, args) -> {
                    if (methode.getDeclaringClass() == Object.class) {
                        return methode.invoke(shards[0], args);
                    }
                    switch (methode.getName()) {
                        case "nombreDeShards":
                            return shards.length;
                        case "pourShard":
                            return shards[(Integer) args[0]];
                        default:
                            break;
                    }
                    MagasinExecutions cible = shards[0];
                    if (args != null && args.length > 0 && args[0] instanceof Long id) {
                        for (MagasinExecutions s : shards) {
                            if (s.production(id).isPresent()) {
                                cible = s;
                                break;
                            }
                        }
                    }
                    try {
                        return methode.invoke(cible, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
