package com.homelab.guetteur.metriques;

import com.homelab.guetteur.execution.Ordonnanceur;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.LongAdder;

/**
 * Cumul de l'activité de l'ordonnanceur. Le bilan de l'ordonnanceur se remet à zéro à chaque lecture (toutes les 30 s) ;
 * ici les compteurs ne font que croître, comme Prometheus l'attend, et les jauges gardent le dernier bilan.
 */
public class Activite implements Traitement.Observateur {

    private final LongAdder executes = new LongAdder();
    private final LongAdder sautes = new LongAdder();
    private final LongAdder sansReponse = new LongAdder();
    private final LongAdder resultats = new LongAdder();
    private final LongAdder echecs = new LongAdder();
    private final LongSupplier millis;
    private volatile long dernierEchecSuite;
    private volatile Ordonnanceur.Bilan dernier = new Ordonnanceur.Bilan(0, 0, 0, 0, 0, 0, 0);

    public Activite() {
        this(System::currentTimeMillis);
    }

    /** @param millis horloge de {@link #dernierEchecSuite()}, en millisecondes */
    public Activite(LongSupplier millis) {
        this.millis = millis;
    }

    /** Un résultat de contrôle vient d'être traité (actif ou passif) : compté dès qu'il arrive, sans attendre le bilan de 30 s. */
    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition transition) {
        resultats.increment();
    }

    /** La suite d'un résultat (base, journal, notification) a échoué. */
    public void echecSuite() {
        dernierEchecSuite = millis.getAsLong();
        echecs.increment();
    }

    long echecs() {
        return echecs.sum();
    }

    long resultats() {
        return resultats.sum();
    }

    /** Instant du dernier échec de suite, ou 0. */
    long dernierEchecSuite() {
        return dernierEchecSuite;
    }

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
