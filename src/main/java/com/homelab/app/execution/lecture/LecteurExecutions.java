package com.homelab.app.execution.lecture;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Façade de lecture des productions et des runs que le magasin d'exécution garde (conception §5.7). Les écrans lisent
 * l'archive dans postgres comme avant, et ajoutent ce que cette façade rend : en mode {@code redis} les productions
 * présentes dans Redis (actives, ou terminées et pas encore purgées par l'archive) ; en mode {@code postgres} rien
 * ({@link #actif()} est faux), donc aucun écran ne change.
 *
 * <p>Règle de fusion : une production présente dans le magasin masque la ligne postgres de même id (un run est actif OU
 * archivé, jamais les deux ; la fenêtre entre l'{@code INSERT} de l'archive et la purge des clés est couverte).
 */
public interface LecteurExecutions {

    /** Vrai si l'état d'exécution vit dans le magasin (mode {@code redis}). */
    boolean actif();

    /** Compteurs d'exécution lus en O(1) (jamais un parcours des productions) ; vide en mode {@code postgres}. */
    default Optional<Comptes> comptes() {
        return Optional.empty();
    }

    /** Runs prêts par type, runs {@code RUNNING} (tous types) et productions actives. */
    record Comptes(Map<com.homelab.app.domain.JobType, Long> enFile, long enCours, long productionsActives) {
    }

    /** Productions du magasin avec leurs runs, triées par id ; {@code chaines} non vide restreint à ces chaînes. */
    List<ProductionVue> productions(Set<Long> chaines);

    /** Une production du magasin ; vide si elle n'y est pas (inconnue, ou purgée après archivage). */
    Optional<ProductionVue> production(long productionId);

    /** Entité {@link Production} non persistée, de même JSON que celle de postgres ; jamais sauvegardée. */
    Production entite(ProductionVue production);

    /** Entités {@link Run} non persistées des runs de la production (par id), de même JSON que celles de postgres. */
    List<Run> entitesDesRuns(ProductionVue production);

    /** Run terminé qui compte dans la durée prévue d'un job. */
    record EchantillonDuree(long runId, long productionId, java.time.Instant debut, java.time.Instant fin) {
    }

    /**
     * Runs DONE_OK du job, non forcés, de durée strictement positive, dans les productions du magasin (les plus récents d'abord) ;
     * lecture d'ensemble gardée {@code scheduler.moteur.lecture-cache-ms} (pas d'index par job).
     */
    List<EchantillonDuree> echantillonsDuree(long jobId);

    /** Identifiants de toutes les productions du magasin (elles masquent les mêmes lignes de l'archive) ; même cache. */
    Set<Long> idsDesProductions();

    /** Noms de jobs (un par id existant). */
    Map<Long, String> nomsDesJobs(java.util.Collection<Long> ids);

    /** Noms d'agents (un par id existant). */
    Map<Long, String> nomsDesAgents(java.util.Collection<Long> ids);
}
