package com.homelab.app.execution.memoire;

import com.homelab.app.execution.Echeance;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.shard.ShardRouter;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Double de test : une façade à N shards faite de N magasins indépendants, routée STRICTEMENT comme {@code MagasinShards}
 * (jamais par recherche) :
 * <ul>
 *   <li>par chaîne ({@code ShardRouter.shardDeChaine}) : {@code creerProduction} (avec contrôle de cohérence des identifiants)
 *       et les méthodes {@link #PAR_CHAINE} ;</li>
 *   <li>par identifiant ({@code ShardRouter.shardDe}) : toute autre méthode dont le premier argument est un {@code long}
 *       (production ou run), et les lots {@code runsDe}, {@code productionsDe}, {@code demarrerLot},
 *       {@code programmerEcheances} découpés puis recomposés dans l'ordre ;</li>
 *   <li>{@code battreInstance} : tous les shards ; toute autre méthode (verrous, flux, files globales…) : shard 0
 *       (coordinateur) — ne l'utiliser que pour ce que les tests exercent, les files globales passent par {@code pourShard}.</li>
 * </ul>
 */
public final class MagasinMemoireShards {

    private static final Set<String> PAR_CHAINE = Set.of("derniereOccurrence", "idProduction", "chaineActive", "nombreProductionsActives",
            "productionsDeLaChaine", "supprimerProductionsDeLaChaine");

    private MagasinMemoireShards() {
    }

    public static MagasinExecutions creer(MagasinExecutions... shards) {
        return creer(new ShardRouter(shards.length), shards);
    }

    @SuppressWarnings("unchecked")
    public static MagasinExecutions creer(ShardRouter router, MagasinExecutions... shards) {
        return (MagasinExecutions) Proxy.newProxyInstance(MagasinExecutions.class.getClassLoader(),
                new Class<?>[]{MagasinExecutions.class}, (proxy, methode, args) -> {
                    if (methode.getDeclaringClass() == Object.class) {
                        return methode.invoke(shards[0], args);
                    }
                    String nom = methode.getName();
                    switch (nom) {
                        case "nombreDeShards":
                            return shards.length;
                        case "pourShard":
                            return shards[(Integer) args[0]];
                        case "battreInstance":
                            for (MagasinExecutions s : shards) {
                                appeler(s, methode, args);
                            }
                            return null;
                        case "creerProduction": {
                            EtatProduction p = (EtatProduction) args[0];
                            int shard = router.shardDeChaine(p.chaineId());
                            if (router.shardDe(p.id()) != shard) {
                                throw new IllegalArgumentException("Production " + p.id() + " hors du shard de sa chaîne");
                            }
                            for (EtatRun r : (List<EtatRun>) args[1]) {
                                if (router.shardDe(r.id()) != shard) {
                                    throw new IllegalArgumentException("Run " + r.id() + " hors du shard de sa production");
                                }
                            }
                            return appeler(shards[shard], methode, args);
                        }
                        case "runsDe":
                            return decouper(router, shards, methode, (List<Object>) args[0], o -> ((RefRun) o).productionId(), null);
                        case "productionsDe":
                            return decouper(router, shards, methode, (List<Object>) args[0], o -> (Long) o, null);
                        case "demarrerLot":
                            return decouper(router, shards, methode, (List<Object>) args[0], o -> ((Prise) o).productionId(),
                                    args[1]);
                        case "programmerEcheances": {
                            Map<Integer, Map<String, Instant>> parShard = new TreeMap<>();
                            ((Map<String, Instant>) args[0]).forEach((cle, quand) -> parShard
                                    .computeIfAbsent(router.shardDe(Echeance.lire(cle).production()), k -> new HashMap<>())
                                    .put(cle, quand));
                            parShard.forEach((shard, lot) -> appelerSansErreur(shards[shard], methode, lot));
                            return null;
                        }
                        default:
                            break;
                    }
                    if (args != null && args.length > 0 && args[0] instanceof Long id) {
                        int shard = PAR_CHAINE.contains(nom) ? router.shardDeChaine(id) : router.shardDe(id);
                        return appeler(shards[shard], methode, args);
                    }
                    return appeler(shards[0], methode, args);
                });
    }

    private static Object appeler(MagasinExecutions cible, Method methode, Object[] args) throws Throwable {
        try {
            return methode.invoke(cible, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void appelerSansErreur(MagasinExecutions cible, Method methode, Object arg) {
        try {
            appeler(cible, methode, new Object[]{arg});
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** Découpe un lot par shard d'identifiant, appelle chaque shard, recompose les résultats dans l'ordre d'entrée. */
    @SuppressWarnings("unchecked")
    private static Object decouper(ShardRouter router, MagasinExecutions[] shards, Method methode, List<Object> lot,
                                   java.util.function.ToLongFunction<Object> cle, Object second) throws Throwable {
        Object[] res = new Object[lot.size()];
        Map<Integer, List<Integer>> parShard = new TreeMap<>();
        for (int i = 0; i < lot.size(); i++) {
            parShard.computeIfAbsent(router.shardDe(cle.applyAsLong(lot.get(i))), k -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<Integer, List<Integer>> e : parShard.entrySet()) {
            List<Object> sous = new ArrayList<>();
            e.getValue().forEach(i -> sous.add(lot.get(i)));
            List<Object> r = (List<Object>) appeler(shards[e.getKey()], methode,
                    second == null ? new Object[]{sous} : new Object[]{sous, second});
            for (int j = 0; j < sous.size(); j++) {
                res[e.getValue().get(j)] = r.get(j);
            }
        }
        return Collections.unmodifiableList(Arrays.asList(res));
    }
}
