package com.homelab.guetteur.execution;

import com.homelab.guetteur.livestatus.Donnees;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Point de passage unique d'un résultat, actif ou passif : nouvel état, puis ceux qui en dépendent. */
public class Traitement {

    private static final Logger LOG = LoggerFactory.getLogger(Traitement.class);

    /** {@code connuAvant} faux : premier résultat de l'objet. Types : 0 SOFT, 1 HARD. */
    public record Transition(boolean connuAvant, int etatAvant, int typeAvant, int etat, int type, int essai,
            int dernierHard, String sortie) {

        public boolean change() {
            return !connuAvant || etat != etatAvant;
        }
    }

    public interface Observateur {
        void apres(Donnees.Surveille cible, Transition transition);
    }

    private final LongSupplier horloge;
    private final List<Observateur> observateurs;

    private volatile Predicate<Donnees.Surveille> injoignable = cible -> false;

    private volatile Runnable echecSuite = () -> {
    };

    /** Appelé chaque fois que la suite d'un résultat (observateur) échoue : base injoignable, par exemple. */
    public void surEchecSuite(Runnable action) {
        this.echecSuite = action;
    }

    public void injoignableSi(Predicate<Donnees.Surveille> condition) {
        this.injoignable = condition;
    }

    public Traitement(LongSupplier horloge, List<Observateur> observateurs) {
        this.horloge = horloge;
        this.observateurs = List.copyOf(observateurs);
    }

    public Map<String, Object> appliquer(Donnees.Surveille cible, ResultatControle resultat) {
        var ligne = cible.ligne();
        // un résultat passif peut arriver pendant un contrôle actif du même objet
        synchronized (ligne) {
            boolean connu = entier(ligne, "has_been_checked") == 1;
            int etatAvant = entier(ligne, "state");
            int typeAvant = entier(ligne, "state_type");
            int hardAvant = entier(ligne, "last_hard_state");
            var changements = new HashMap<>(Etats.suivant(ligne, resultat, cible.definition().service() == null,
                    injoignable.test(cible), horloge.getAsLong()));
            changements.put("staleness", 0.0);
            ligne.maj(changements);
            var transition = new Transition(connu, etatAvant, typeAvant, (int) changements.get("state"),
                    (int) changements.get("state_type"), (int) changements.get("current_attempt"), hardAvant,
                    resultat.sortie());
            for (var observateur : observateurs) {
                try {
                    observateur.apres(cible, transition);
                } catch (RuntimeException e) {
                    // l'état est déjà à jour : une panne de la base ne doit pas arrêter les contrôles
                    LOG.error("Suite du résultat en échec : {} / {}", cible.definition().hote(),
                            cible.definition().service(), e);
                    echecSuite.run();
                }
            }
            return changements;
        }
    }

    private static int entier(Map<String, Object> ligne, String colonne) {
        return ligne.get(colonne) instanceof Number n ? n.intValue() : 0;
    }
}
