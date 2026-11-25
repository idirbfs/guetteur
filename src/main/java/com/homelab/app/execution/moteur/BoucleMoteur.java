package com.homelab.app.execution.moteur;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * Fil de consommation de la réplique (mode redis, {@code scheduler.enabled=true}) : enchaîne les cycles du
 * {@link MoteurRedis} toutes les {@code scheduler.moteur.prise-ms}. Aucun lease : toutes les répliques consomment. Une
 * exception dans un cycle est journalisée et ne tue pas le fil.
 */
@Component
@ConditionalOnExpression("'${scheduler.moteur.mode:postgres}'=='redis' and '${scheduler.enabled:true}'=='true'")
public class BoucleMoteur {

    private static final Logger log = LoggerFactory.getLogger(BoucleMoteur.class);

    private final MoteurRedis moteur;
    private final SchedulerProperties proprietes;
    private final EntretienMoteur entretien;
    private volatile boolean actif;
    private Thread fil;
    private Thread filEvaluation;

    public BoucleMoteur(MoteurRedis moteur, SchedulerProperties proprietes, EntretienMoteur entretien) {
        this.entretien = entretien;
        this.moteur = moteur;
        this.proprietes = proprietes;
    }

    @PostConstruct
    void demarrer() {
        actif = true;
        entretien.demarrerBattement();
        fil = new Thread(this::boucler, "moteur-redis");
        fil.setDaemon(true);
        fil.start();
        if (proprietes.getMoteur().isEvaluationSeparee()) {
            filEvaluation = new Thread(this::boucleEvaluation, "moteur-redis-evaluation");
            filEvaluation.setDaemon(true);
            filEvaluation.start();
        }
        for (int i = 1; i < proprietes.getMoteur().getPriseBoucles(); i++) {
            Thread t = new Thread(this::boucleSupplementaire, "moteur-redis-prise-" + i);
            t.setDaemon(true);
            t.start();
            filsSupplementaires.add(t);
        }
    }

    private final java.util.List<Thread> filsSupplementaires = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Boucle de prise supplémentaire : mêmes prises et lancements que la boucle principale, sans entretien ni évaluation. */
    private void boucleSupplementaire() {
        while (actif) {
            try {
                moteur.cyclePriseSupplementaire();
            } catch (RuntimeException e) {
                log.error("Boucle de prise supplémentaire du moteur Redis en échec : {}", e.toString());
            }
            try {
                Thread.sleep(proprietes.getMoteur().getPriseMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void boucler() {
        while (actif) {
            try {
                if (proprietes.getMoteur().isEvaluationSeparee()) {
                    moteur.cycleSansEvaluation();
                } else {
                    moteur.cycle();
                }
            } catch (RuntimeException e) {
                log.error("Cycle du moteur Redis en échec : {}", e.toString());
            }
            try {
                Thread.sleep(proprietes.getMoteur().getPriseMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Évaluation des productions dues dans son propre fil : une fin de run était évaluée au plus tôt au cycle suivant, derrière
     * les prises et lancements du cycle (2,7 s à 800 fins/s) ; débit plafonné par le nombre de productions évaluées par cycle.
     */
    private void boucleEvaluation() {
        while (actif) {
            try {
                moteur.cycleEvaluation();
                if (moteur.dernieresDues() == 0) {
                    Thread.sleep(proprietes.getMoteur().getPriseMs());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("Boucle d'évaluation du moteur Redis en échec : {}", e.toString());
                try {
                    Thread.sleep(proprietes.getMoteur().getPriseMs());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @PreDestroy
    void arreter() throws InterruptedException {
        actif = false;
        entretien.arreter();
        if (fil != null) {
            fil.interrupt();
            fil.join(5000);
        }
        if (filEvaluation != null) {
            filEvaluation.interrupt();
            filEvaluation.join(5000);
        }
        for (Thread t : filsSupplementaires) {
            t.interrupt();
            t.join(5000);
        }
    }
}
