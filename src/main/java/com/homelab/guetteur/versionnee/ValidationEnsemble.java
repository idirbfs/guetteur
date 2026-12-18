package com.homelab.guetteur.versionnee;

import java.util.Map;
import java.util.Optional;

/** Dit si un ensemble (un lot par application) forme une configuration que Guetteur accepte de charger. */
@FunctionalInterface
public interface ValidationEnsemble {

    /** Vide : l'ensemble est accepté ; sinon la raison du refus. */
    Optional<String> refus(Map<String, Lot> ensemble);
}
