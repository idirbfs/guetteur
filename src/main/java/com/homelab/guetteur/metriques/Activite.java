package com.homelab.guetteur.metriques;

import com.homelab.guetteur.execution.Ordonnanceur;
import java.util.concurrent.atomic.LongAdder;

/**
 * Cumul de l'activité de l'ordonnanceur. Le bilan de l'ordonnanceur se remet à zéro à chaque lecture (toutes les 30 s) ;
 * ici les compteurs ne font que croître, comme Prometheus l'attend, et les jauges gardent le dernier bilan.
 */
public class Activite {

    private final LongAdder executes = new LongAdder();
    private final LongAdder sautes = new LongAdder();
    private final LongAdder sansReponse = new LongAdder();
    private volatile Ordonnanceur.Bilan dernier = new Ordonnanceur.Bilan(0, 0, 0, 0, 0, 0, 0);

    public void ajouter(Ordonnanceur.Bilan bilan) {
        executes.add(bilan.executes());
        sautes.add(bilan.creneauxSautes());
        sansReponse.add(bilan.sansReponse());
        dernier = bilan;
    }

    long executes() {
        return executes.sum();
    }

    long sautes() {
        return sautes.sum();
    }

    long sansReponse() {
        return sansReponse.sum();
    }

    Ordonnanceur.Bilan dernier() {
        return dernier;
    }
}
