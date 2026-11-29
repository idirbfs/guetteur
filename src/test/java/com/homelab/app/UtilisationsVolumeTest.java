package com.homelab.app;

import com.homelab.app.scheduler.UtilisationsService;
import com.homelab.app.scheduler.UtilisationsService.Type;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #282 : une liste complète reste rapide avec 200 objets par type et 5 000 jobs : une requête groupée par type de lien, pas
 * de N+1. Le seuil est large (H2 en mémoire, CI chargée) : il attrape une dérive en N+1, pas une variation de quelques ms.
 */
@SpringBootTest
class UtilisationsVolumeTest {

    private static final long SEUIL_MS = 400;

    @Autowired UtilisationsService utilisations;
    @Autowired JdbcTemplate jdbc;

    private long insere(String sql, Object... args) {
        var cle = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c -> {
            var ps = c.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, cle);
        return cle.getKey().longValue();
    }

    @Test
    void listeCompleteSousLeSeuilAvec200ObjetsEt5000Jobs() {
        String m = String.valueOf(System.nanoTime());
        long env = 0;
        try {
            env = jouer(m);
        } finally {
            retirer(env, m);
        }
    }

    /** Retire les objets du test : sans propriétaire, ils seraient visibles de tous les environnements des autres tests. */
    private void retirer(long env, String m) {
        jdbc.update("delete from job_ressource where job_id in (select j.id from job j join chain c on c.id = j.chain_id "
                + "where c.environment_id = ?)", env);
        jdbc.update("delete from chain_step where chain_id in (select id from chain where environment_id = ?)", env);
        jdbc.update("delete from job where chain_id in (select id from chain where environment_id = ?)", env);
        jdbc.update("delete from chain where environment_id = ?", env);
        jdbc.update("delete from environment where id = ?", env);
        jdbc.update("delete from connexion where name like ?", "vcx-" + m + "-%");
        jdbc.update("delete from ressource where name like ?", "vr-" + m + "-%");
    }

    private long jouer(String m) {
        long env = insere("insert into environment (code) values (?)", "VOL" + m.substring(m.length() - 9));
        List<Object[]> connexions = new ArrayList<>();
        List<Long> ressources = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            connexions.add(new Object[]{"vcx-" + m + "-" + i});
            ressources.add(insere("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, "
                    + "updated_at) values (NULL, ?, 'QUOTA', 5, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", "vr-" + m + "-" + i));
        }
        jdbc.batchUpdate("insert into connexion (environment_id, name, type, created_at, updated_at) values "
                + "(NULL, ?, 'JDBC', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", connexions);
        List<Object[]> liens = new ArrayList<>();
        for (int c = 0; c < 200; c++) {
            long chaine = insere("insert into chain (environment_id, name) values (?, ?)", env, "vc-" + c);
            for (int j = 0; j < 25; j++) {
                String payload = "{\"connexion\":\"vcx-" + m + "-" + ((c + j) % 200) + "\"}";
                long job = insere("insert into job (name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, "
                        + "enabled, propager_erreur, chain_id, priorite) values (?, 'SQL_SCRIPT', ?, 60, 0, 10, true, true, ?, 0)",
                        "vj-" + j, payload, chaine);
                jdbc.update("insert into chain_step (chain_id, job_id, name, order_hint, retired) values (?, ?, ?, 1, false)",
                        chaine, job, "vj-" + j);
                liens.add(new Object[]{job, ressources.get((c + j) % 200)});
            }
        }
        jdbc.batchUpdate("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 1)", liens);

        for (Type type : new Type[]{Type.RESSOURCE, Type.CONNEXION}) {
            utilisations.resumes(type, (c, code) -> true); // échauffement : plans et classes chargés
            long debut = System.nanoTime();
            var resumes = utilisations.resumes(type, (c, code) -> true);
            long ms = (System.nanoTime() - debut) / 1_000_000;
            assertThat(resumes.size()).as(type + " : objets utilisés").isGreaterThanOrEqualTo(200);
            assertThat(ms).as(type + " : liste complète en ms").isLessThan(SEUIL_MS);
        }
        return env;
    }
}
