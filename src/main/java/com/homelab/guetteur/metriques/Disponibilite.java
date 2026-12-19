package com.homelab.guetteur.metriques;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Ce pod contrôle-t-il vraiment ? Sert à la sonde de disponibilité (readinessProbe) du StatefulSet : une mise à jour ne
 * remplace le pod suivant que lorsque celui qu'on vient de recréer a prouvé qu'il travaille, pas seulement que son port
 * Livestatus répond.
 *
 * <p>Un pod est disponible quand : les contrôles sont inactifs (rien à vérifier), ou il n'a aucun objet à contrôler, ou il a
 * traité au moins {@code min(objets, 3)} résultats depuis son démarrage <b>et</b> aucune des suites d'un résultat (base,
 * journal) n'a échoué depuis 60 s. <b>Une fois disponible, il le reste</b> : la sonde sert à la mise à jour, elle ne doit pas
 * retirer le pod du service pendant une panne de la base.
 */
public class Disponibilite {

    private static final int RESULTATS_ATTENDUS = 3;
    private static final long FENETRE_ECHEC_MS = 60_000;

    private final boolean controlesActifs;
    private final IntSupplier objets;
    private final Activite activite;
    private final LongSupplier millis;
    private volatile boolean acquise;

    public Disponibilite(boolean controlesActifs, IntSupplier objets, Activite activite, LongSupplier millis) {
        this.controlesActifs = controlesActifs;
        this.objets = objets;
        this.activite = activite;
        this.millis = millis;
    }

    public boolean prete() {
        if (acquise) {
            return true;
        }
        if (raison() == null) {
            acquise = true;
        }
        return acquise;
    }

    /** Pourquoi ce pod n'est pas disponible ; {@code null} s'il l'est (ou l'est déjà devenu). */
    public String raison() {
        if (acquise || !controlesActifs) {
            return null;
        }
        int n = objets.getAsInt();
        if (n == 0) {
            return null;
        }
        long attendus = Math.min(n, RESULTATS_ATTENDUS);
        long traites = activite.resultats();
        if (traites < attendus) {
            return traites + (traites > 1 ? " résultats" : " résultat") + " sur " + attendus + " attendus";
        }
        long dernier = activite.dernierEchecSuite();
        if (dernier > 0 && millis.getAsLong() - dernier < FENETRE_ECHEC_MS) {
            return "échec d'écriture des résultats il y a moins de 60 s";
        }
        return null;
    }
}
