package com.homelab.app.execution.moteur;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Retard de démarrage observé par cette réplique (#259) : le moteur y additionne le {@code retardMs} de chaque run démarré
 * (attente entre la mise en file et le démarrage, déjà calculée par le script de démarrage : coût de mesure nul). La lecture
 * rend la moyenne de la fenêtre courante et de la précédente ; une fenêtre sans démarrage ne compte pas (0 si aucune).
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ObservateurRetardDemarrage {

    /** Fenêtre (index = ms / fenêtre) de la dernière mesure, et la précédente si elle lui est contiguë. */
    private long indexCourant = Long.MIN_VALUE;
    private long sommeCourante;
    private long nombreCourant;
    private long sommePrecedente;
    private long nombrePrecedente;

    /** Ajoute le retard d'un run démarré à {@code maintenant} (négatif = 0). */
    public synchronized void enregistrer(long retardMs, Instant maintenant, long fenetreMs) {
        avancer(index(maintenant, fenetreMs));
        sommeCourante += Math.max(0, retardMs);
        nombreCourant++;
    }

    /** Retard moyen (ms) des démarrages de la fenêtre courante et de la précédente ; 0 sans démarrage. */
    public synchronized long retardMoyen(Instant maintenant, long fenetreMs) {
        avancer(index(maintenant, fenetreMs));
        long n = nombreCourant + nombrePrecedente;
        return n == 0 ? 0 : (sommeCourante + sommePrecedente) / n;
    }

    private static long index(Instant maintenant, long fenetreMs) {
        return Math.floorDiv(maintenant.toEpochMilli(), Math.max(1, fenetreMs));
    }

    /** Fait glisser les fenêtres jusqu'à {@code index} (jamais en arrière : une horloge qui recule garde la fenêtre courante). */
    private void avancer(long index) {
        if (index <= indexCourant) {
            return;
        }
        if (index == indexCourant + 1) {
            sommePrecedente = sommeCourante;
            nombrePrecedente = nombreCourant;
        } else {
            sommePrecedente = 0;
            nombrePrecedente = 0;
        }
        sommeCourante = 0;
        nombreCourant = 0;
        indexCourant = index;
    }
}
