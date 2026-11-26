package com.homelab.app.execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Identifiants de runs et de productions du moteur Redis, réservés par blocs de {@link #TAILLE_BLOC} dans les
 * séquences {@code run_id_bloc} et {@code production_id_bloc} (migration V48). Un {@code nextval} réserve tout un bloc :
 * l'attribution d'un identifiant n'interroge la base qu'une fois par bloc, et deux répliques ne reçoivent jamais le
 * même bloc. Un bloc non épuisé est perdu à l'arrêt (des trous, jamais de doublon). La base n'est pas lue au
 * démarrage : le premier bloc est réservé au premier appel.
 */
@Component
public class BlocsIdentifiants {

    /** Égale à l'INCREMENT BY des séquences de la migration V48. */
    public static final long TAILLE_BLOC = 10_000L;

    private final JdbcTemplate jdbc;
    /** Une source de blocs par (type, shard, nombre de shards). */
    private final Map<String, Source> sources = new ConcurrentHashMap<>();

    /** Sources du cas sans sharding (0 sur 1), sans construction de clé ni recherche dans la table à chaque identifiant. */
    private final Source sourceRun1;
    private final Source sourceProduction1;

    public BlocsIdentifiants(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.sourceRun1 = source("run_id_bloc", 0, 1);
        this.sourceProduction1 = source("production_id_bloc", 0, 1);
    }

    /** Identifiant consécutif (un seul shard). */
    public long prochainRun() {
        return sourceRun1.suivant();
    }

    public long prochaineProduction() {
        return sourceProduction1.suivant();
    }

    /** Identifiant de run congru à {@code shard} modulo {@code shards}, jamais rendu deux fois. */
    public long prochainRun(int shard, int shards) {
        return source("run_id_bloc", shard, shards).suivant();
    }

    public long prochaineProduction(int shard, int shards) {
        return source("production_id_bloc", shard, shards).suivant();
    }

    private Source source(String sequence, int shard, int shards) {
        if (shards < 1 || shards > TAILLE_BLOC || shard < 0 || shard >= shards) {
            throw new IllegalArgumentException("Shard invalide : " + shard + "/" + shards);
        }
        return sources.computeIfAbsent(sequence + ":" + shard + "/" + shards, k -> new Source(sequence, shard, shards));
    }

    /**
     * Bloc courant d'un (type, shard) : prochain à rendre et fin exclue. Seuls les nombres de résidu {@code shard}
     * du bloc sont rendus (pas de {@code shards}) ; deux shards ne partagent donc jamais un identifiant.
     */
    private final class Source {
        private final String sequence;
        private final int shard;
        private final int shards;
        private long prochain;
        private long fin;

        Source(String sequence, int shard, int shards) {
            this.sequence = sequence;
            this.shard = shard;
            this.shards = shards;
        }

        synchronized long suivant() {
            while (prochain >= fin) {
                Long debut = jdbc.queryForObject("select nextval('" + sequence + "')", Long.class);
                if (debut == null) {
                    throw new IllegalStateException("Séquence " + sequence + " sans valeur");
                }
                prochain = debut + Math.floorMod(shard - debut, (long) shards);
                fin = debut + TAILLE_BLOC;
            }
            long id = prochain;
            prochain += shards;
            return id;
        }
    }
}
