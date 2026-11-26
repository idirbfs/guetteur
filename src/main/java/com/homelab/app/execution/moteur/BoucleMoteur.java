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
    private final java.util.List<Thread> fils = new java.util.concurrent.CopyOnWriteArrayList<>();

    public BoucleMoteur(MoteurRedis moteur, SchedulerProperties proprietes, EntretienMoteur entretien) {
        this.entretien = entretien;
        this.moteur = moteur;
        this.proprietes = proprietes;
    }

    /**
     * Démarre les boucles de CHAQUE shard : principale (entretien, prise, lancement), évaluation séparée, et
     * {@code prise-boucles - 1} boucles de prise supplémentaires. Les réglages s'appliquent par shard. Sans sharding, noms
     * d'avant : {@code moteur-redis}, {@code moteur-redis-evaluation}, {@code moteur-redis-prise-N} ; avec N > 1 shards :
     * {@code moteur-redis-<shard>-prise-<k>} (k = 0 pour la principale) et {@code moteur-redis-<shard>-evaluation}.
     */
    @PostConstruct
    void demarrer() {
        actif = true;
        entretien.demarrerBattement();
        int shards = moteur.nombreDeShards();
        for (int shard = 0; shard < shards; shard++) {
            final int s = shard;
            String base = shards > 1 ? "moteur-redis-" + shard : "moteur-redis";
            lancer(shards > 1 ? base + "-prise-0" : base, () -> boucler(s));
            if (proprietes.getMoteur().isEvaluationSeparee()) {
                lancer(base + "-evaluation", () -> boucleEvaluation(s));
            }
            for (int i = 1; i < proprietes.getMoteur().getPriseBoucles(); i++) {
                lancer(base + "-prise-" + i, () -> boucleSupplementaire(s));
            }
        }
    }

    private void lancer(String nom, Runnable corps) {
        Thread t = new Thread(corps, nom);
        t.setDaemon(true);
        t.start();
        fils.add(t);
    }

    /** Boucle de prise supplémentaire : mêmes prises et lancements que la boucle principale, sans entretien ni évaluation. */
    private void boucleSupplementaire(int shard) {
        while (actif) {
            try {
                moteur.cyclePriseSupplementaire(shard);
            } catch (RuntimeException e) {
                log.error("Boucle de prise supplémentaire du moteur Redis (shard {}) en échec : {}", shard, e.toString());
            }
            try {
                Thread.sleep(proprietes.getMoteur().getPriseMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void boucler(int shard) {
        while (actif) {
            try {
                if (proprietes.getMoteur().isEvaluationSeparee()) {
                    moteur.cycleSansEvaluation(shard);
                } else {
                    moteur.cycle(shard);
                }
            } catch (RuntimeException e) {
                log.error("Cycle du moteur Redis (shard {}) en échec : {}", shard, e.toString());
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
     * Évaluation des productions dues d'un shard dans son propre fil : une fin de run était évaluée au plus tôt au cycle
     * suivant, derrière les prises et lancements du cycle (2,7 s à 800 fins/s) ; débit plafonné par le nombre de productions
     * évaluées par cycle.
     */
    private void boucleEvaluation(int shard) {
        while (actif) {
            try {
                moteur.cycleEvaluation(shard);
                if (moteur.dernieresDues(shard) == 0) {
                    Thread.sleep(proprietes.getMoteur().getPriseMs());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("Boucle d'évaluation du moteur Redis (shard {}) en échec : {}", shard, e.toString());
                try {
                    Thread.sleep(proprietes.getMoteur().getPriseMs());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Noms des fils démarrés (tests). */
    java.util.List<String> nomsDesFils() {
        return fils.stream().map(Thread::getName).toList();
    }

    @PreDestroy
    void arreter() throws InterruptedException {
        actif = false;
        entretien.arreter();
        for (Thread t : fils) {
            t.interrupt();
        }
        for (Thread t : fils) {
            t.join(5000);
        }
    }
}
