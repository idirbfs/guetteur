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
    /** Avancement ciblé (#148) : seulement les productions signalées ; nul (tests) = avancement complet. */
    private final Supplier<Resultat> avancementCible;
    private final long regroupementMs;
    /** Runs dont la transition a été signalée depuis le dernier réveil : leurs productions sont ciblées. */
    private final java.util.Set<Long> runsSignales = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Vrai si un signal sans run (K8S, signal générique) attend : il demande un avancement complet. */
    private final java.util.concurrent.atomic.AtomicBoolean complet = new java.util.concurrent.atomic.AtomicBoolean();
    @Autowired(required = false)
    private com.homelab.app.repository.RunRepository runRepository;
    @Autowired(required = false)
    private RunScheduler runScheduler;
    private final BlockingQueue<Object> signal = new ArrayBlockingQueue<>(1);
    private volatile Thread fil;
    private volatile boolean actif = true;

    @Autowired
    public ReveilMoteur(Engine engine, SchedulerProperties properties) {
        this(engine::essayerAvancement, engine::avancerCiblees, properties.getReveilRegroupementMs());
    }

    /** Avancement fourni (tests) : tout signal demande l'avancement complet. */
    public ReveilMoteur(Supplier<Resultat> avancement, long regroupementMs) {
        this(avancement, null, regroupementMs);
    }

    ReveilMoteur(Supplier<Resultat> avancement, Supplier<Resultat> avancementCible, long regroupementMs) {
        this.avancement = avancement;
        this.avancementCible = avancementCible;
        this.regroupementMs = Math.max(0, regroupementMs);
    }

    /** Un run vient de changer d'état (après commit). Les transitions faites par l'avancement lui-même sont ignorées. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surAvancementDemande(AvancementDemande evenement) {
        if (RunScheduler.enAvancement()) {
            return;
        }
        if (avancementCible != null && evenement.runId() != null) {
            runsSignales.add(evenement.runId()); // seule sa production sera avancée (#148)
            signal.offer(Boolean.TRUE);
            return;
        }
        demander();
    }

    /** Demande un avancement complet dès que possible ; sans effet si une demande est déjà en attente. */
    public void demander() {
        complet.set(true);
        signal.offer(Boolean.TRUE);
    }

    /** Demande l'avancement des productions déjà signalées au moteur ({@link RunScheduler#cibler}) : minuteurs de relance. */
    public void demanderCible() {
        signal.offer(Boolean.TRUE);
    }

    @PostConstruct
    public void demarrer() {
        if (runScheduler != null && avancementCible != null) {
            runScheduler.surReveilCible(this::demanderCible);
        }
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

    /** Productions des runs signalés, transmises au moteur (une requête par réveil). Run introuvable : ignoré. */
    private void ciblerLesRunsSignales() {
        if (runsSignales.isEmpty() || runScheduler == null || runRepository == null) {
            if (!runsSignales.isEmpty()) {
                runsSignales.clear();
                complet.set(true); // pas de quoi cibler : avancement complet
            }
            return;
        }
        java.util.List<Long> runs = new java.util.ArrayList<>();
        for (java.util.Iterator<Long> it = runsSignales.iterator(); it.hasNext(); ) {
            runs.add(it.next());
            it.remove();
        }
        java.util.Set<Long> productions = new java.util.HashSet<>();
        for (int i = 0; i < runs.size(); i += 5000) {
            for (Object[] ligne : runRepository.productionsDesRuns(runs.subList(i, Math.min(runs.size(), i + 5000)))) {
                productions.add((Long) ligne[1]);
            }
        }
        runScheduler.cibler(productions);
    }

    private void boucle() {
        while (actif) {
            try {
                signal.take();
                if (regroupementMs > 0) {
                    Thread.sleep(regroupementMs); // une rafale de fins ne déclenche qu'un avancement
                }
                signal.clear();
                boolean rejouer = false;
                if (avancementCible != null) {
                    ciblerLesRunsSignales();
                    // un passage en cours (passe complète) traite les productions signalées entre deux tranches ; sinon on rejoue
                    rejouer = avancementCible.get() == Resultat.OCCUPE;
                }
                if (avancementCible == null || complet.getAndSet(false)) {
                    if (avancement.get() == Resultat.OCCUPE) {
                        complet.set(true); // un tick tourne : il ne verra peut-être pas cette transition, on rejoue à sa fin
                        rejouer = true;
                    }
                }
                if (rejouer) {
                    Thread.sleep(50);
                    signal.offer(Boolean.TRUE);
                } else if (runScheduler != null && runScheduler.aDesCibles()) {
                    signal.offer(Boolean.TRUE); // budget de l'avancement ciblé épuisé : on reprend tout de suite le reste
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
