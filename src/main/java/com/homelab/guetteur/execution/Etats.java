package com.homelab.guetteur.execution;

import java.util.HashMap;
import java.util.Map;

/** Transition d'état Nagios : un problème est SOFT jusqu'au dernier essai, puis HARD. */
public final class Etats {
    private static final String LAST_HARD_STATE = "last_hard_state";


    private static final int SOFT = 0;
    private static final int HARD = 1;

    private Etats() {
    }

    public static Map<String, Object> suivant(Map<String, Object> actuel, ResultatControle r, boolean hote,
            long maintenant) {
        return suivant(actuel, r, hote, false, maintenant);
    }

    /** {@code injoignable} : un hôte en échec derrière des parents en panne est UNREACHABLE (2). */
    public static Map<String, Object> suivant(Map<String, Object> actuel, ResultatControle r, boolean hote,
            boolean injoignable, long maintenant) {
        int avant = entier(actuel, "state");
        int etat = hote ? (r.code() <= 1 ? 0 : injoignable ? 2 : 1) : r.code();
        int essais = entier(actuel, "max_check_attempts");
        boolean connu = entier(actuel, "has_been_checked") == 1;
        int essai;
        int type;
        if (etat == 0) {
            essai = 1;
            type = HARD;
        } else {
            essai = !connu || avant == 0 ? 1
                    : Math.min(essais, entier(actuel, "current_attempt")
                            + (entier(actuel, "state_type") == SOFT ? 1 : 0));
            type = essai >= essais ? HARD : SOFT;
        }
        var changements = new HashMap<String, Object>();
        changements.put("state", etat);
        changements.put("state_type", type);
        changements.put("current_attempt", essai);
        changements.put("has_been_checked", 1);
        changements.put("plugin_output", r.sortie());
        changements.put("long_plugin_output", r.suite());
        changements.put("perf_data", r.mesures());
        changements.put("execution_time", r.dureeMs() / 1000.0);
        changements.put("last_check", maintenant);
        if (!connu || etat != avant) {
            changements.put("last_state", avant);
            changements.put("last_state_change", maintenant);
        }
        if (type == HARD && (!connu || etat != entier(actuel, LAST_HARD_STATE))) {
            changements.put(LAST_HARD_STATE, etat);
            changements.put("last_hard_state_change", maintenant);
        }
        changements.put("hard_state", type == HARD ? etat : entier(actuel, LAST_HARD_STATE));
        return changements;
    }

    private static int entier(Map<String, Object> ligne, String colonne) {
        return ligne.get(colonne) instanceof Number n ? n.intValue() : 0;
    }
}
