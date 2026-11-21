package com.homelab.app.scheduler.run;

import com.homelab.app.scheduler.LeasePerdu;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fins de runs d'une passe d'avancement, écrites par lots (#147). Un succès conclu pendant la passe (exécuteur sondé par
 * poll : SIMULE, K8S_JOB, sous-chaîne) n'a plus sa propre transaction : il est déposé ici et écrit avec d'autres par
 * {@link RunStateService#terminerLot}, dès que le lot est plein et à la fin de la passe. Au profil du 21/11/2026, 68 % du
 * temps d'un commit était l'attente du journal de PostgreSQL : moins de commits, moins d'attente.
 *
 * <p>Actif seulement sur les fils où la passe l'a ouvert ({@link #pourLeFil}) ; ailleurs (fils des exécuteurs, API),
 * chaque fin garde sa transaction. Un lot qui échoue laisse ses runs RUNNING : le poll de la passe suivante les conclut à
 * nouveau (conclusion idempotente) ; un lease repris arrête la passe ({@link LeasePerdu} propagé).
 */
public final class CollecteurFins {

    private static final Logger log = LoggerFactory.getLogger(CollecteurFins.class);
    private static final ThreadLocal<CollecteurFins> COURANT = new ThreadLocal<>();

    private final RunStateService runState;
    private final int lot;
    private final ConcurrentLinkedQueue<RunStateService.FinDeRun> file = new ConcurrentLinkedQueue<>();
    private final AtomicInteger taille = new AtomicInteger();

    CollecteurFins(RunStateService runState, int lot) {
        this.runState = runState;
        this.lot = Math.max(1, lot);
    }

    /** Collecteur ouvert sur ce fil, ou {@code null} : la fin garde alors sa propre transaction. */
    static CollecteurFins courant() {
        return COURANT.get();
    }

    /** Exécute {@code travail} avec ce collecteur ouvert sur le fil courant. */
    void pourLeFil(Runnable travail) {
        CollecteurFins avant = COURANT.get();
        COURANT.set(this);
        try {
            travail.run();
        } finally {
            if (avant == null) {
                COURANT.remove();
            } else {
                COURANT.set(avant);
            }
        }
    }

    void ajouter(RunStateService.FinDeRun fin) {
        file.add(fin);
        if (taille.incrementAndGet() >= lot) {
            ecrire(lot);
        }
    }

    /** Écrit tout ce qui reste (fin de passe). */
    void vider() {
        while (!file.isEmpty()) {
            ecrire(lot);
        }
    }

    private void ecrire(int max) {
        List<RunStateService.FinDeRun> lu = new ArrayList<>(Math.min(max, 64));
        RunStateService.FinDeRun f;
        while (lu.size() < max && (f = file.poll()) != null) {
            taille.decrementAndGet();
            lu.add(f);
        }
        if (lu.isEmpty()) {
            return;
        }
        try {
            runState.terminerLot(lu);
        } catch (LeasePerdu e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Lot de {} fins de runs non écrit ({}) : le poll suivant les conclura à nouveau", lu.size(),
                    e.getClass().getSimpleName());
        }
    }
}
