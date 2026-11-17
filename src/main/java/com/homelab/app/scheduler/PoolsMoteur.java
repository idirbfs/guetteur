package com.homelab.app.scheduler;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pools bornés du moteur : création des productions et démarrage des runs d'un même passage. Chaque tâche tient au plus
 * une connexion à la fois ; la taille est plafonnée à Hikari moins une réserve d'au moins 10 % (aux exécuteurs, fins de runs
 * et API). Aucune tâche n'emprunte deux connexions à la fois (une transaction de lot, ou un CAS REQUIRES_NEW sans transaction
 * englobante) : un fil qui attend une connexion attend qu'une autre tâche termine, jamais d'interblocage par épuisement. Taille 1 (ou pool Hikari minuscule) : {@code null}, le moteur reste séquentiel.
 */
@Component
public class PoolsMoteur {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PoolsMoteur.class);

    private final ExecutorService creation;
    private final ExecutorService demarrage;

    public PoolsMoteur(SchedulerProperties properties, ObjectProvider<DataSource> dataSource) {
        int hikari = 10;
        DataSource ds = dataSource.getIfAvailable();
        if (ds instanceof HikariDataSource h) {
            hikari = h.getMaximumPoolSize();
        } else {
            log.warn("Datasource non Hikari ({}) : taille de pool supposée à {} pour plafonner les fils du moteur", ds, hikari);
        }
        // une réserve reste libre pour les exécuteurs, les fins de runs et l'API ; au-delà, les fils attendraient une connexion
        int plafond = Math.max(1, hikari - Math.max(2, hikari / 10));
        this.creation = creer("moteur-creation", Math.min(properties.getCreationThreads(), plafond));
        this.demarrage = creer("moteur-demarrage", Math.min(properties.getDemarrageThreads(), plafond));
        log.info("Pools du moteur : plafond {} fils (Hikari {}), création {} fils, démarrage {} fils (1 = séquentiel)", plafond, hikari,
                Math.min(properties.getCreationThreads(), plafond), Math.min(properties.getDemarrageThreads(), plafond));
    }

    private static ExecutorService creer(String nom, int taille) {
        if (taille <= 1) {
            return null;
        }
        AtomicInteger n = new AtomicInteger();
        return Executors.newFixedThreadPool(taille, r -> {
            Thread t = new Thread(r, nom + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** Pool de création des productions ; {@code null} : séquentiel. */
    public ExecutorService creation() {
        return creation;
    }

    /** Pool de démarrage des runs ; {@code null} : séquentiel. */
    public ExecutorService demarrage() {
        return demarrage;
    }

    @PreDestroy
    public void arreter() {
        if (creation != null) {
            creation.shutdownNow();
        }
        if (demarrage != null) {
            demarrage.shutdownNow();
        }
    }
}
