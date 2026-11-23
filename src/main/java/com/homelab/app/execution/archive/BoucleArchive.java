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
    private Thread fil;

    public BoucleArchive(Archiveur archiveur, SchedulerProperties proprietes) {
        this.archiveur = archiveur;
        this.proprietes = proprietes;
    }

    @PostConstruct
    void demarrer() {
        actif = true;
        fil = new Thread(this::boucler, "archiveur-redis");
        fil.setDaemon(true);
        fil.start();
    }

    private void boucler() {
        while (actif) {
            int archivees = 0;
            try {
                archivees = archiveur.cycle();
            } catch (RuntimeException e) {
                log.error("Cycle de l'archiveur en échec : {}", e.toString());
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
        if (fil != null) {
            fil.interrupt();
            fil.join(5000);
        }
    }
}
