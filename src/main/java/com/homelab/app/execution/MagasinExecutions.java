package com.homelab.app.execution;

import com.homelab.app.domain.RunStatus;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Port du stockage de l'état d'exécution (productions et runs actifs) : implémentations Redis et mémoire. */
public interface MagasinExecutions {

    /** Champs que {@link #transition} accepte ; tout autre (secret, payload…) est refusé. */
    Set<String> CHAMPS_AUTORISES = Set.of("tentative", "debut", "fin", "instance", "code", "motif");

    /** Crée la production et ses runs (WAITING) ; faux si (chaîne, date, occurrence) existe déjà. */
    boolean creerProduction(EtatProduction production, List<EtatRun> runs);

    Optional<EtatProduction> production(long productionId);

    Optional<EtatRun> run(long productionId, long runId);

    List<EtatRun> runs(long productionId);

    /** CAS atomique : statut attendu -> cible + champs ; publie un événement si FAITE. */
    ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible, Map<String, String> champs);

    /** Lit les événements publiés après l'identifiant donné ("0" = depuis le début), au plus n. */
    List<Evenement> evenements(String apres, int n);

    /** Refuse tout champ hors liste blanche : aucun secret ni payload ne doit atteindre le magasin. */
    static void verifierChamps(Map<String, String> champs) {
        for (String nom : champs.keySet()) {
            if (!CHAMPS_AUTORISES.contains(nom)) {
                throw new IllegalArgumentException("Champ refusé dans le magasin d'exécution : " + nom);
            }
        }
    }
}
