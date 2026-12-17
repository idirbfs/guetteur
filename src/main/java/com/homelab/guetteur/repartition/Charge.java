package com.homelab.guetteur.repartition;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.PeriodeHoraire;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Charge d'un hôte (avec ses services) pour chaque heure de la semaine : {@link #CRENEAUX} valeurs. Un contrôle pèse
 * {@code durée / intervalle} (le nombre moyen de contrôles en vol, loi de Little) pendant les heures où sa période de
 * contrôle est ouverte ; la durée vient des états mesurés, à défaut c'est {@link #PLANCHER}.
 */
public final class Charge {

    /** Une valeur par heure de la semaine, du lundi 0 h au dimanche 23 h. */
    public static final int CRENEAUX = 7 * 24;
    /** Durée retenue sous ce seuil, ou sans mesure : un contrôle coûte au moins un envoi et une réponse. */
    public static final double PLANCHER = 0.05;
    private static final int ECHANTILLONS = 4;

    private Charge() {
    }

    /** Créneau (0 à {@link #CRENEAUX} - 1) d'un instant. */
    public static int creneau(LocalDateTime instant) {
        return (instant.getDayOfWeek().getValue() - 1) * 24 + instant.getHour();
    }

    /**
     * @param durees durée mesurée en secondes de chaque objet, clé « hôte\nservice » (service vide pour un hôte)
     * @param depuis jour à partir duquel on regarde la semaine à venir : les exceptions de date des périodes en font partie
     * @return la charge de chaque hôte, par heure de la semaine ; un hôte sans contrôle actif a une charge nulle
     */
    public static Map<String, double[]> parHote(Configuration c, Map<String, Double> durees, LocalDate depuis) {
        var ouverture = new HashMap<String, double[]>();
        var charges = new HashMap<String, double[]>();
        c.hotes().forEach(h -> charges.put(h.hote(), new double[CRENEAUX]));
        var objets = new java.util.ArrayList<>(c.hotes());
        objets.addAll(c.services());
        for (var s : objets) {
            var profil = charges.get(s.hote());
            if (profil == null || !s.options().actifs() || s.intervalle().isZero()) {
                continue;
            }
            String cle = s.hote() + "\n" + (s.service() == null ? "" : s.service());
            double duree = Math.max(PLANCHER, durees.getOrDefault(cle, PLANCHER));
            double poids = duree / s.intervalle().toSeconds();
            var ouvert = ouverture.computeIfAbsent(s.options().periodeControle(),
                    nom -> ouverture(c.periodes().get(nom), depuis));
            for (int t = 0; t < CRENEAUX; t++) {
                profil[t] += poids * ouvert[t];
            }
        }
        return charges;
    }

    /** Part de chaque heure de la semaine où la période est ouverte ; sans période connue, toujours. */
    static double[] ouverture(PeriodeHoraire periode, LocalDate depuis) {
        var ouvert = new double[CRENEAUX];
        if (periode == null) {
            java.util.Arrays.fill(ouvert, 1);
            return ouvert;
        }
        for (int jour = 0; jour < 7; jour++) {
            var date = depuis.plusDays(jour);
            for (int heure = 0; heure < 24; heure++) {
                int ouverts = 0;
                for (int k = 0; k < ECHANTILLONS; k++) {
                    if (periode.contient(date.atTime(heure, k * 60 / ECHANTILLONS))) {
                        ouverts++;
                    }
                }
                ouvert[creneau(date.atTime(heure, 0))] = (double) ouverts / ECHANTILLONS;
            }
        }
        return ouvert;
    }
}
