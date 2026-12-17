package com.homelab.guetteur;

import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.repartition.Repartition;
import java.io.PrintStream;
import java.nio.file.Path;

/** Lit la configuration comme au démarrage, sans rien lancer. */
final class Verification {

    private Verification() {
    }

    /** Pour Thruk et le redémarrage : 0 si la configuration est acceptée, 1 sinon, avec la raison. */
    static int executer(Path configuration, PrintStream sortie) {
        return executer(configuration, sortie, 1);
    }

    /** {@code total} : nombre de réplicas ; le découpage entre eux est vérifié aussi (étiquettes, parents, dépendances). */
    static int executer(Path configuration, PrintStream sortie, int total) {
        return executer(configuration, sortie, total, false);
    }

    /**
     * {@code dynamique} : répartition dynamique, où parents et dépendances ne sont plus refusés entre hôtes de réplicas
     * différents (le chef les garde ensemble) ; restent refusés une étiquette hors bornes ou deux étiquettes différentes
     * dans un groupe d'hôtes liés.
     */
    static int executer(Path configuration, PrintStream sortie, int total, boolean dynamique) {
        try {
            var lue = ChargeurConfiguration.charger(configuration);
            if (dynamique) {
                Repartition.verifier(lue, total);
            } else {
                Partage.verifier(lue, total);
            }
            Notificateur.verifier(lue);
            sortie.println("Configuration valide : " + lue.hotes().size() + " hôte(s), " + lue.services().size()
                    + " service(s)");
            return 0;
        } catch (ErreurConfiguration | java.io.UncheckedIOException e) {
            sortie.println("Configuration refusée : " + e.getMessage());
            return 1;
        }
    }
}
