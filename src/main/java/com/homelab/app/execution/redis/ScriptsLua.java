package com.homelab.app.execution.redis;

import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Scripts Lua du classpath ({@code redis/*.lua}) : SCRIPT LOAD une fois, EVALSHA ensuite, rechargement sur NOSCRIPT. */
final class ScriptsLua {

    private final Map<String, String> sources = new ConcurrentHashMap<>();
    private final Map<String, String> empreintes = new ConcurrentHashMap<>();

    private String source(String nom) {
        return sources.computeIfAbsent(nom, n -> {
            try (InputStream in = ScriptsLua.class.getResourceAsStream("/redis/" + n + ".lua")) {
                if (in == null) {
                    throw new IllegalStateException("Script Lua introuvable : " + n);
                }
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Script Lua illisible : " + n, e);
            }
        });
    }

    /** Exécute le script ; renvoie son résultat entier. */
    long executer(RedisCommands<String, String> redis, String nom, String[] cles, String[] args) {
        String sha = empreintes.computeIfAbsent(nom, n -> redis.scriptLoad(source(n)));
        try {
            return redis.evalsha(sha, ScriptOutputType.INTEGER, cles, args);
        } catch (RedisNoScriptException e) {
            String nouveau = redis.scriptLoad(source(nom));
            empreintes.put(nom, nouveau);
            return redis.evalsha(nouveau, ScriptOutputType.INTEGER, cles, args);
        }
    }

    /** Exécute le script ; renvoie son résultat liste, converti en chaînes. */
    java.util.List<String> executerListe(RedisCommands<String, String> redis, String nom, String[] cles, String[] args) {
        String sha = empreintes.computeIfAbsent(nom, n -> redis.scriptLoad(source(n)));
        java.util.List<Object> brut;
        try {
            brut = redis.evalsha(sha, ScriptOutputType.MULTI, cles, args);
        } catch (RedisNoScriptException e) {
            String nouveau = redis.scriptLoad(source(nom));
            empreintes.put(nom, nouveau);
            brut = redis.evalsha(nouveau, ScriptOutputType.MULTI, cles, args);
        }
        return brut.stream().map(String::valueOf).toList();
    }

    /** Exécute le script ; renvoie son résultat brut (listes imbriquées, chaînes et entiers). */
    java.util.List<Object> executerBrut(RedisCommands<String, String> redis, String nom, String[] cles, String[] args) {
        String sha = empreintes.computeIfAbsent(nom, n -> redis.scriptLoad(source(n)));
        try {
            return redis.evalsha(sha, ScriptOutputType.MULTI, cles, args);
        } catch (RedisNoScriptException e) {
            String nouveau = redis.scriptLoad(source(nom));
            empreintes.put(nom, nouveau);
            return redis.evalsha(nouveau, ScriptOutputType.MULTI, cles, args);
        }
    }
}
