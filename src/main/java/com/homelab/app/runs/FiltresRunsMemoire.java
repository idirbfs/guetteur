package com.homelab.app.runs;

import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.web.AppAuth;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Les filtres de la page Runs ({@link FiltresRuns}) appliqués en Java aux runs du magasin d'exécution : même sémantique que
 * leur version SQL (listes « in », bornes, sous-chaîne littérale insensible à la casse, droits par portée).
 */
final class FiltresRunsMemoire {

    private FiltresRunsMemoire() {
    }

    /** Droits : comme {@link FiltresRuns#restreindre} (portées {@code APP:<id>} de la chaîne ou {@code ENV:<code>}). */
    static boolean autorise(AppAuth.Acces acces, ProductionVue p) {
        if (p.chaine() == null) {
            return false; // chaîne supprimée : le SQL la cache (jointure interne sur chain)
        }
        if (acces.tout()) {
            return true;
        }
        Set<Long> chaines = new HashSet<>();
        Set<String> environnements = new HashSet<>();
        for (String portee : acces.portees()) {
            if (portee.startsWith("APP:")) {
                try {
                    chaines.add(Long.parseLong(portee.substring(4)));
                } catch (NumberFormatException ignore) {
                    // portée mal formée : ne donne aucun accès
                }
            } else if (portee.startsWith("ENV:")) {
                environnements.add(portee.substring(4));
            }
        }
        return chaines.contains(p.chaineId()) || (p.environnementCode() != null && environnements.contains(p.environnementCode()));
    }

    /** Filtres de dimension (partagés avec les statistiques). */
    static boolean dimensions(FiltresRuns f, ProductionVue p, RunVue r) {
        return (f.statuts().isEmpty() || f.statuts().contains(r.statut()))
                && (f.types().isEmpty() || f.types().contains(r.type()))
                && (f.environnements().isEmpty() || (p.environnementCode() != null && f.environnements().contains(p.environnementCode())))
                && (f.chaines().isEmpty() || f.chaines().contains(p.chaineId()))
                && (f.jobs().isEmpty() || f.jobs().contains(r.jobId()))
                && (f.agents().isEmpty() || (r.agentId() != null && f.agents().contains(r.agentId())))
                && (f.instances().isEmpty() || (r.instance() != null && f.instances().contains(r.instance())));
    }

    /** Filtres de liste seule, sauf {@code texte} (qui demande le nom du job : voir {@link #texte}). */
    static boolean listeSeule(FiltresRuns f, RunVue r) {
        Long duree = r.dureeMs();
        return (f.codeSortie() == null || f.codeSortie().equals(r.code()))
                && (f.tentativesMin() == null || r.tentative() >= f.tentativesMin())
                && (f.dureeMin() == null || (duree != null && duree >= f.dureeMin()))
                && (f.dureeMax() == null || (duree != null && duree <= f.dureeMax()))
                && (f.retardMin() == null || (r.retardMs() != null && r.retardMs() >= f.retardMin()))
                && (f.detailsTexte() == null || (r.details() != null
                        && r.details().toLowerCase(Locale.ROOT).contains(f.detailsTexte().toLowerCase(Locale.ROOT))))
                && (!f.forces() || r.force())
                && (!f.orphelins() || (r.details() != null && r.details().startsWith(FiltresRuns.PREFIXE_ORPHELIN)));
    }

    /** Filtre {@code texte} : sous-chaîne (insensible à la casse) du nom du job ou de la chaîne. */
    static boolean texte(FiltresRuns f, String nomJob, String nomChaine) {
        if (f.texte() == null) {
            return true;
        }
        String motif = f.texte().toLowerCase(Locale.ROOT);
        return (nomJob != null && nomJob.toLowerCase(Locale.ROOT).contains(motif))
                || (nomChaine != null && nomChaine.toLowerCase(Locale.ROOT).contains(motif));
    }
}
