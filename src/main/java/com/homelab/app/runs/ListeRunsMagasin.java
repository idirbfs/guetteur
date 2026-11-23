package com.homelab.app.runs;

import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.web.AppAuth;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Part de la page Runs qui vit dans le magasin d'exécution : lignes des runs des productions non archivées, filtrées,
 * triées et bornées comme la requête SQL de {@link ListeRuns} (mêmes filtres, même clé de tri décroissante sur (clé, id)).
 * La fusion avec l'archive postgres est faite par {@link ListeRuns}.
 */
@Component
public class ListeRunsMagasin {

    private static final int LONGUEUR_EXTRAIT = 200;

    /** Lignes du magasin et identifiants de toutes ses productions (qui masquent les mêmes lignes de l'archive). */
    record Part(List<RunLigne> lignes, Set<Long> productions) {
    }

    private final LecteurExecutions lecteur;

    public ListeRunsMagasin(LecteurExecutions lecteur) {
        this.lecteur = lecteur;
    }

    boolean actif() {
        return lecteur.actif();
    }

    /**
     * Au plus {@code max} lignes triées, strictement après le curseur ({@code cleCurseur} : {@link Instant} ou {@link Long},
     * {@code idCurseur}), nul pour la première page.
     */
    Part lire(FiltresRuns f, ListeRuns.Tri tri, int max, Comparable<?> cleCurseur, Long idCurseur, AppAuth.Acces acces) {
        List<ProductionVue> productions = lecteur.productions(new HashSet<>(f.chaines()));
        Set<Long> ids = new HashSet<>();
        List<Object[]> candidats = new ArrayList<>();
        for (ProductionVue p : productions) {
            ids.add(p.id());
            if (!FiltresRunsMemoire.autorise(acces, p)) {
                continue;
            }
            for (RunVue r : p.runs()) {
                if (periode(f, tri, r) && FiltresRunsMemoire.dimensions(f, p, r) && FiltresRunsMemoire.listeSeule(f, r)) {
                    candidats.add(new Object[]{p, r});
                }
            }
        }
        Map<Long, String> nomsJobs = new HashMap<>();
        if (f.texte() != null) {
            nomsJobs.putAll(lecteur.nomsDesJobs(candidats.stream().map(c -> ((RunVue) c[1]).jobId()).collect(java.util.stream.Collectors.toSet())));
            candidats.removeIf(c -> !FiltresRunsMemoire.texte(f, nomsJobs.get(((RunVue) c[1]).jobId()), ((ProductionVue) c[0]).chaine()));
        }
        candidats.sort((a, b) -> {
            RunVue ra = (RunVue) a[1];
            RunVue rb = (RunVue) b[1];
            int c = comparer(cle(rb, tri), cle(ra, tri));
            return c != 0 ? c : Long.compare(rb.id(), ra.id());
        });
        List<Object[]> retenus = new ArrayList<>();
        for (Object[] c : candidats) {
            RunVue r = (RunVue) c[1];
            if (cleCurseur != null && !apres(cle(r, tri), r.id(), cleCurseur, idCurseur)) {
                continue;
            }
            retenus.add(c);
            if (retenus.size() >= max) {
                break;
            }
        }
        Set<Long> aNommer = new HashSet<>();
        Set<Long> agents = new HashSet<>();
        for (Object[] c : retenus) {
            RunVue r = (RunVue) c[1];
            if (!nomsJobs.containsKey(r.jobId())) {
                aNommer.add(r.jobId());
            }
            if (r.agentId() != null) {
                agents.add(r.agentId());
            }
        }
        nomsJobs.putAll(lecteur.nomsDesJobs(aNommer));
        Map<Long, String> nomsAgents = lecteur.nomsDesAgents(agents);
        List<RunLigne> lignes = new ArrayList<>(retenus.size());
        for (Object[] c : retenus) {
            ProductionVue p = (ProductionVue) c[0];
            RunVue r = (RunVue) c[1];
            lignes.add(new RunLigne(r.id(), p.id(), p.date(), p.chaineId(), p.chaine(), p.environnementCode(), r.jobId(),
                    nomsJobs.get(r.jobId()), r.type().name(), r.statut().name(), r.tentative(), r.debut(), r.fin(), r.dureeMs(),
                    r.retardMs(), r.code(), r.agentId() == null ? null : nomsAgents.get(r.agentId()), r.instance(),
                    r.details() == null ? null : r.details().substring(0, Math.min(r.details().length(), LONGUEUR_EXTRAIT))));
        }
        return new Part(lignes, ids);
    }

    private static boolean periode(FiltresRuns f, ListeRuns.Tri tri, RunVue r) {
        Instant t = tri == ListeRuns.Tri.FIN ? r.fin() : r.debut();
        return t != null && !t.isBefore(f.du()) && t.isBefore(f.au());
    }

    /** Clé de tri d'un run (instant ou entier ; les valeurs absentes des tris durée et retard valent -1). */
    static Comparable<?> cle(RunVue r, ListeRuns.Tri tri) {
        return switch (tri) {
            case DEBUT -> r.debut();
            case FIN -> r.fin();
            case DUREE -> r.dureeMs() == null ? -1L : r.dureeMs();
            case RETARD -> r.retardMs() == null ? -1L : r.retardMs();
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static int comparer(Comparable a, Comparable b) {
        return a.compareTo(b);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean apres(Comparable cle, long id, Comparable cleCurseur, long idCurseur) {
        int c = cle.compareTo(cleCurseur);
        return c < 0 || (c == 0 && id < idCurseur);
    }
}
