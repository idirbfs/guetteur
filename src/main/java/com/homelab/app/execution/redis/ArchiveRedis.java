package com.homelab.app.execution.redis;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivable;
import io.lettuce.core.Consumer;
import io.lettuce.core.RedisBusyException;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAutoClaimArgs;
import io.lettuce.core.XGroupCreateArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.sync.RedisCommands;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Archive du magasin Redis : flux {@code app0000:archive} (groupe {@code archiveur}), lecture d'une production terminée,
 * purge de ses clés et index des productions d'une chaîne. Séparé de {@link MagasinRedis} pour que ce dernier ne porte
 * que des délégations. Aucun secret ni payload : les champs lus sont ceux que le magasin y a écrits.
 */
final class ArchiveRedis {

    static final String FLUX_ARCHIVE = MagasinRedis.PREFIXE + "archive";
    static final String GROUPE = "archiveur";

    private final Supplier<RedisCommands<String, String>> redis;
    private final ScriptsLua scripts;
    private volatile boolean groupeCree;

    ArchiveRedis(Supplier<RedisCommands<String, String>> redis, ScriptsLua scripts) {
        this.redis = redis;
        this.scripts = scripts;
    }

    static String cleProductions(long chaine) {
        return MagasinRedis.PREFIXE + "chaine:" + chaine + ":productions";
    }

    private static String cleAttente(long p) {
        return MagasinRedis.PREFIXE + "{p" + p + "}:attente";
    }

    private static String cleUnique(long chaine, LocalDate date, int occurrence) {
        return MagasinRedis.PREFIXE + "unique:" + chaine + ":" + date + ":" + occurrence;
    }

    void demander(long productionId) {
        redis.get().xadd(FLUX_ARCHIVE, Map.of("production", String.valueOf(productionId)));
    }

    /** Crée le groupe depuis le début du flux (les demandes déjà ajoutées sont lues) ; déjà créé = sans effet. */
    private void garantirGroupe(RedisCommands<String, String> r) {
        if (groupeCree) {
            return;
        }
        try {
            r.xgroupCreate(io.lettuce.core.XReadArgs.StreamOffset.from(FLUX_ARCHIVE, "0"), GROUPE,
                    XGroupCreateArgs.Builder.mkstream());
        } catch (RedisBusyException e) {
            // BUSYGROUP : un autre consommateur l'a créé
        }
        groupeCree = true;
    }

    List<DemandeArchivage> aArchiver(String consommateur, int n, long reclamerApresMs) {
        RedisCommands<String, String> r = redis.get();
        garantirGroupe(r);
        Consumer<String> moi = Consumer.from(GROUPE, consommateur);
        List<DemandeArchivage> res = new ArrayList<>();
        try {
            lire(r, moi, n, reclamerApresMs, res);
        } catch (RedisCommandExecutionException e) {
            if (e.getMessage() == null || !e.getMessage().startsWith("NOGROUP")) {
                throw e;
            }
            groupeCree = false; // base vidée ou flux supprimé : on recrée le groupe une fois
            garantirGroupe(r);
            res.clear();
            lire(r, moi, n, reclamerApresMs, res);
        }
        return res;
    }

    private static void lire(RedisCommands<String, String> r, Consumer<String> moi, int n, long reclamerApresMs,
                             List<DemandeArchivage> res) {
        // 1. demandes livrées à un consommateur muet (crash, échec) : reprises
        var repris = r.xautoclaim(FLUX_ARCHIVE, XAutoClaimArgs.Builder.xautoclaim(moi, Duration.ofMillis(reclamerApresMs), "0-0")
                .count(n));
        if (repris != null) {
            for (StreamMessage<String, String> m : repris.getMessages()) {
                ajouter(res, m);
            }
        }
        // 2. nouvelles demandes
        int reste = n - res.size();
        if (reste > 0) {
            List<StreamMessage<String, String>> nouvelles = r.xreadgroup(moi, XReadArgs.Builder.count(reste),
                    XReadArgs.StreamOffset.lastConsumed(FLUX_ARCHIVE));
            for (StreamMessage<String, String> m : nouvelles) {
                ajouter(res, m);
            }
        }
    }

    private static void ajouter(List<DemandeArchivage> res, StreamMessage<String, String> m) {
        String p = m.getBody() == null ? null : m.getBody().get("production");
        if (p != null) {
            res.add(new DemandeArchivage(m.getId(), Long.parseLong(p)));
        }
    }

    void acquitter(String entreeId) {
        RedisCommands<String, String> r = redis.get();
        r.xack(FLUX_ARCHIVE, GROUPE, entreeId);
        r.xdel(FLUX_ARCHIVE, entreeId);
    }

    /** Accuse plusieurs entrées en deux commandes (XACK puis XDEL sur la liste d'identifiants). */
    void acquitter(java.util.Collection<String> entreeIds) {
        if (entreeIds.isEmpty()) {
            return;
        }
        RedisCommands<String, String> r = redis.get();
        String[] ids = entreeIds.toArray(String[]::new);
        r.xack(FLUX_ARCHIVE, GROUPE, ids);
        r.xdel(FLUX_ARCHIVE, ids);
    }

    long enAttente() {
        return redis.get().xlen(FLUX_ARCHIVE);
    }

    Optional<ProductionArchivable> lire(long productionId, Optional<EtatProduction> production,
                                        java.util.function.Function<Long, List<EtatRun>> runs) {
        RedisCommands<String, String> r = redis.get();
        if (production.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> champsProduction = new HashMap<>(r.hgetall(MagasinRedis.clePro(productionId)));
        List<ProductionArchivable.RunArchivable> liste = new ArrayList<>();
        for (EtatRun run : runs.apply(productionId)) {
            liste.add(new ProductionArchivable.RunArchivable(run,
                    new HashMap<>(r.hgetall(MagasinRedis.cleRun(productionId, run.id())))));
        }
        return Optional.of(new ProductionArchivable(production.get(), champsProduction, liste));
    }

    boolean purger(long productionId, long gardeUniciteS, boolean forcer) {
        RedisCommands<String, String> r = redis.get();
        List<io.lettuce.core.KeyValue<String, String>> h = r.hmget(MagasinRedis.clePro(productionId), "chaine", "date",
                "occurrence");
        if (h.get(0).isEmpty() || h.get(1).isEmpty() || h.get(2).isEmpty()) {
            return false;
        }
        long chaine = Long.parseLong(h.get(0).getValue());
        LocalDate date = LocalDate.parse(h.get(1).getValue());
        int occurrence = Integer.parseInt(h.get(2).getValue());
        Set<String> runIds = r.smembers(MagasinRedis.cleRuns(productionId));
        List<String> cles = new ArrayList<>(List.of(MagasinRedis.clePro(productionId), MagasinRedis.cleRuns(productionId),
                cleAttente(productionId), MagasinRedis.ACTIVES, MagasinRedis.cleActives(chaine), MagasinRedis.A_EVALUER,
                cleProductions(chaine), cleUnique(chaine, date, occurrence), MagasinRedis.cleDerniere(chaine, date)));
        for (String id : runIds) {
            cles.add(MagasinRedis.cleRun(productionId, Long.parseLong(id)));
        }
        return scripts.executer(r, "purger-archivee", cles.toArray(String[]::new),
                new String[]{String.valueOf(productionId), String.valueOf(gardeUniciteS), String.valueOf(occurrence),
                        forcer ? "1" : "0"}) == 1;
    }

    /** Ids des productions encore dans le magasin pour la chaîne (index écrit à la création). */
    List<Long> idsDeLaChaine(long chaineId) {
        return redis.get().smembers(cleProductions(chaineId)).stream().map(Long::parseLong).sorted().toList();
    }

    void indexer(long chaineId, long productionId) {
        redis.get().sadd(cleProductions(chaineId), String.valueOf(productionId));
    }

    void desindexer(long chaineId, long productionId) {
        redis.get().srem(cleProductions(chaineId), String.valueOf(productionId));
    }

    void viderIndex(long chaineId) {
        redis.get().del(cleProductions(chaineId));
    }

    static boolean terminal(ProductionStatus s) {
        return ProductionStatus.TERMINAUX.contains(s);
    }
}
