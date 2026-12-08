package com.homelab.guetteur.execution;

import com.homelab.guetteur.livestatus.Donnees;

/** Avance le prochain contrôle d'un objet. */
public interface Planificateur {

    /** {@code force} : même si les contrôles actifs de l'objet sont désactivés. */
    void relancer(Donnees.Surveille cible, long quandSecondes, boolean force);
}
