package com.homelab.app.scheduler.limites;

import com.homelab.app.scheduler.SchedulerProperties;

import java.time.Duration;
import java.time.Instant;

/**
 * État de la contre-pression globale (#259), calcul pur : entrée dès qu'une mesure atteint son seuil d'entrée, sortie après la
 * durée minimale d'activation quand TOUTES les mesures sont repassées sous leur seuil de sortie (hystérésis). Une mesure à -1
 * (non mesurée, plafond à 0) ne compte jamais. Sans Redis ni Spring : testé seul.
 */
public final class EtatContrePression {

    /** Première mesure qui a déclenché l'activation. */
    public enum Motif { RETARD, RUNS_ACTIFS, PRODUCTIONS_ACTIVES }

    /**
     * @param retardMs           retard moyen de démarrage observé (ms)
     * @param runsActifs         runs RUNNING + prêts en file, -1 si non mesuré
     * @param productionsActives productions actives, -1 si non mesuré
     */
    public record Mesure(long retardMs, long runsActifs, long productionsActives) {
    }

    private boolean active;
    private Instant depuis;
    private Motif motif;

    /** Met à jour l'état d'après la mesure et le renvoie (vrai = créneaux CYCLIC ignorés). */
    public synchronized boolean evaluer(Mesure m, Instant maintenant, SchedulerProperties.Moteur.ContrePression cfg) {
        if (!active) {
            Motif declencheur = declencheur(m, cfg);
            if (declencheur != null) {
                active = true;
                depuis = maintenant;
                motif = declencheur;
            }
            return active;
        }
        if (Duration.between(depuis, maintenant).toMillis() < cfg.getDureeMinimaleMs()) {
            return true;
        }
        if (normal(m, cfg)) {
            reinitialiser();
        }
        return active;
    }

    private static Motif declencheur(Mesure m, SchedulerProperties.Moteur.ContrePression cfg) {
        if (m.retardMs() >= cfg.getRetardEntreeMs()) {
            return Motif.RETARD;
        }
        if (cfg.getPlafondRunsActifs() > 0 && m.runsActifs() >= cfg.getPlafondRunsActifs()) {
            return Motif.RUNS_ACTIFS;
        }
        if (cfg.getPlafondProductionsActives() > 0 && m.productionsActives() >= cfg.getPlafondProductionsActives()) {
            return Motif.PRODUCTIONS_ACTIVES;
        }
        return null;
    }

    private static boolean normal(Mesure m, SchedulerProperties.Moteur.ContrePression cfg) {
        long sortieRetard = Math.min(cfg.getRetardSortieMs(), cfg.getRetardEntreeMs());
        if (m.retardMs() >= sortieRetard) {
            return false;
        }
        if (cfg.getPlafondRunsActifs() > 0 && m.runsActifs() >= sortie(cfg.getPlafondRunsActifs(), cfg)) {
            return false;
        }
        return cfg.getPlafondProductionsActives() <= 0
                || m.productionsActives() < sortie(cfg.getPlafondProductionsActives(), cfg);
    }

    /** Seuil de sortie d'un plafond : {@code plafond × sortie-pourcent / 100}. */
    private static long sortie(long plafond, SchedulerProperties.Moteur.ContrePression cfg) {
        return plafond * cfg.getSortiePourcent() / 100;
    }

    /** Retour à l'état inactif (fonction désactivée, sortie). */
    public synchronized void reinitialiser() {
        active = false;
        depuis = null;
        motif = null;
    }

    public synchronized boolean active() {
        return active;
    }

    /** Instant d'activation, nul si inactive. */
    public synchronized Instant depuis() {
        return depuis;
    }

    /** Motif de l'activation, nul si inactive. */
    public synchronized Motif motif() {
        return motif;
    }
}
