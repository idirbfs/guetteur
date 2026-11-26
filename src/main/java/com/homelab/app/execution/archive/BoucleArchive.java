package com.homelab.app.execution.archive;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * Fil de l'archiveur de la réplique (mode redis, {@code scheduler.enabled=true}) : un cycle toutes les
 * {@code scheduler.moteur.archive-ms}, enchaîné sans pause tant qu'il reste des productions à archiver. Aucun lease :
 * toutes les répliques archivent. Une exception dans un cycle est journalisée et ne tue pas le fil.
 */
@Component
@ConditionalOnExpression("'${scheduler.moteur.mode:postgres}'=='redis' and '${scheduler.enabled:true}'=='true'")
public class BoucleArchive {

    private static final Logger log = LoggerFactory.getLogger(BoucleArchive.class);

    private final Archiveur archiveur;
    private final SchedulerProperties proprietes;
    private volatile boolean actif;
    private Thread[] fils;

    public BoucleArchive(Archiveur archiveur, SchedulerProperties proprietes) {
        this.archiveur = archiveur;
        this.proprietes = proprietes;
    }

    /** Un fil par shard : les écritures postgres de deux shards se font en parallèle (transactions distinctes). */
    @PostConstruct
    void demarrer() {
        actif = true;
        int n = archiveur.nombreDeShards();
        fils = new Thread[n];
        for (int shard = 0; shard < n; shard++) {
            int s = shard;
            fils[shard] = new Thread(() -> boucler(s), n == 1 ? "archiveur-redis" : "archiveur-redis-" + shard);
            fils[shard].setDaemon(true);
            fils[shard].start();
        }
    }

    private void boucler(int shard) {
        while (actif) {
            int archivees = 0;
            try {
                archivees = archiveur.cycle(shard);
            } catch (RuntimeException e) {
                log.error("Cycle de l'archiveur (shard {}) en échec : {}", shard, e.toString());
            }
            if (archivees > 0) {
                continue; // du travail a été fait : on enchaîne
            }
            try {
                Thread.sleep(proprietes.getMoteur().getArchiveMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @PreDestroy
    void arreter() throws InterruptedException {
        actif = false;
        if (fils != null) {
            for (Thread t : fils) {
                t.interrupt();
            }
            for (Thread t : fils) {
                t.join(5000);
            }
        }
    }
}
