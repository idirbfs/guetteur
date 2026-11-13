package com.homelab.app.scheduler;

import com.homelab.app.scheduler.run.RunScheduler;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Supplier;

/**
 * Réveil immédiat du moteur : quand un run change d'état hors du tick (fin d'une exécution SHELL / HTTP…, échec de
 * création d'un Job), le moteur fait avancer les productions aussitôt, sans attendre le tick rapide (2 s).
 * <p>
 * Tout se passe dans la JVM : un {@link AvancementDemande} est publié par {@code RunStateService}, livré après le commit
 * de la transition, et dépose un signal dans une file d'une place (les signaux en rafale se confondent). Un thread
 * dédié attend ce signal, patiente quelques millisecondes pour regrouper une rafale (40 pods qui finissent ensemble),
 * puis lance un avancement. Les transitions faites PAR l'avancement lui-même ne réveillent rien : il rejoue ses passes.
 * Le tick reste le filet de sécurité (réveil manqué, retries différés, déclencheurs).
 */
@Component
@ConditionalOnProperty(name = "scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class ReveilMoteur {

    private static final Logger log = LoggerFactory.getLogger(ReveilMoteur.class);

    /** Résultat d'une tentative d'avancement. */
    public enum Resultat {
        /** Des productions ont été avancées. */
        AVANCE,
        /** Rien à faire (aucune production active, ou lease détenu par une autre instance). */
        RIEN,
        /** Un tick tourne déjà : le signal doit être rejoué à sa fin. */
        OCCUPE
    }

    private final Supplier<Resultat> avancement;
    private final long regroupementMs;
    private final BlockingQueue<Object> signal = new ArrayBlockingQueue<>(1);
    private volatile Thread fil;
    private volatile boolean actif = true;

    @Autowired
    public ReveilMoteur(Engine engine, SchedulerProperties properties) {
        this(engine::essayerAvancement, properties.getReveilRegroupementMs());
    }

    /** Avancement fourni (tests). */
    public ReveilMoteur(Supplier<Resultat> avancement, long regroupementMs) {
        this.avancement = avancement;
        this.regroupementMs = Math.max(0, regroupementMs);
    }

    /** Un run vient de changer d'état (après commit). Les transitions faites par l'avancement lui-même sont ignorées. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surAvancementDemande(AvancementDemande evenement) {
        if (RunScheduler.enAvancement()) {
            return;
        }
        demander();
    }

    /** Demande un avancement dès que possible ; sans effet si une demande est déjà en attente. */
    public void demander() {
        signal.offer(Boolean.TRUE);
    }

    @PostConstruct
    public void demarrer() {
        Thread t = new Thread(this::boucle, "moteur-reveil");
        t.setDaemon(true);
        fil = t;
        t.start();
    }

    @PreDestroy
    public void arreter() {
        actif = false;
        Thread t = fil;
        if (t != null) {
            t.interrupt();
        }
    }

    private void boucle() {
        while (actif) {
            try {
                signal.take();
                if (regroupementMs > 0) {
                    Thread.sleep(regroupementMs); // une rafale de fins ne déclenche qu'un avancement
                }
                signal.clear();
                if (avancement.get() == Resultat.OCCUPE) {
                    // un tick tourne : il ne verra peut-être pas cette transition, on rejoue à sa fin
                    Thread.sleep(50);
                    demander();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.warn("Réveil du moteur en échec (le tick prendra le relais)", e);
            }
        }
    }
}
