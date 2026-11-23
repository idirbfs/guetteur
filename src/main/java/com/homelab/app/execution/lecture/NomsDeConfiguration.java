package com.homelab.app.execution.lecture;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Noms de configuration (chaînes, environnements, jobs, agents) lus dans postgres pour habiller les productions du
 * magasin. Lectures groupées, sans cache : un renommage est visible tout de suite. Aucun secret : seulement des noms.
 */
@Component
public class NomsDeConfiguration {

    /** Taille des lots d'identifiants d'une requête {@code in (...)}. */
    static final int LOT = 1000;

    /** Chaîne et environnement. */
    public record InfoChaine(String nom, long environnementId, String environnementCode) {
    }

    private final JdbcTemplate jdbc;

    public NomsDeConfiguration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Toutes les chaînes (quelques milliers au plus : une requête). */
    public Map<Long, InfoChaine> chaines() {
        Map<Long, InfoChaine> m = new HashMap<>();
        jdbc.query("select ch.id, ch.name, e.id, e.code from chain ch join environment e on e.id = ch.environment_id",
                rs -> {
                    m.put(rs.getLong(1), new InfoChaine(rs.getString(2), rs.getLong(3), rs.getString(4)));
                });
        return m;
    }

    /** Nom des jobs (un par id demandé qui existe). */
    public Map<Long, String> jobs(Collection<Long> ids) {
        return noms("select id, name from job where id in (", ids);
    }

    /** Type courant des jobs (un par id demandé qui existe). */
    public Map<Long, String> typesDesJobs(Collection<Long> ids) {
        return noms("select id, type from job where id in (", ids);
    }

    /** Nom des agents. */
    public Map<Long, String> agents(Collection<Long> ids) {
        return noms("select id, nom from agent where id in (", ids);
    }

    private Map<Long, String> noms(String debut, Collection<Long> ids) {
        Map<Long, String> m = new HashMap<>();
        List<Long> liste = new ArrayList<>(ids);
        for (int i = 0; i < liste.size(); i += LOT) {
            List<Long> lot = liste.subList(i, Math.min(liste.size(), i + LOT));
            jdbc.query(debut + "?, ".repeat(lot.size() - 1) + "?)", rs -> {
                m.put(rs.getLong(1), rs.getString(2));
            }, lot.toArray());
        }
        return m;
    }
}
