package com.homelab.app.execution;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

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
    private final Source runs = new Source("run_id_bloc");
    private final Source productions = new Source("production_id_bloc");

    public BlocsIdentifiants(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long prochainRun() {
        return runs.suivant();
    }

    public long prochaineProduction() {
        return productions.suivant();
    }

    /** Bloc courant d'un type d'identifiant : prochain à rendre et fin exclue. */
    private final class Source {
        private final String sequence;
        private long prochain;
        private long fin;

        Source(String sequence) {
            this.sequence = sequence;
        }

        synchronized long suivant() {
            if (prochain >= fin) {
                Long debut = jdbc.queryForObject("select nextval('" + sequence + "')", Long.class);
                if (debut == null) {
                    throw new IllegalStateException("Séquence " + sequence + " sans valeur");
                }
                prochain = debut;
                fin = debut + TAILLE_BLOC;
            }
            return prochain++;
        }
    }
}
