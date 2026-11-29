package com.homelab.app.scheduler;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.web.RequeteInvalide;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Journal d'exploitation (#266) : vue de l'audit restreinte aux gestes sur les runs et les productions, aux prises en charge et
 * aux événements du moteur ({@link JournalSysteme}), du plus récent au plus ancien, paginée par curseur (identifiant de la
 * dernière entrée lue). Les entrées antérieures aux colonnes {@code run_id}/{@code production_id} (V51) retrouvent leur run ou
 * leur production par la cible ({@code run <id>}, {@code production <id>}) ; leur motif, écrit alors dans les détails, n'est
 * pas extrait.
 */
@Service
public class JournalService {

    /** Action d'audit → action du journal (contrat de l'écran). */
    static final Map<String, String> ACTIONS = Map.ofEntries(
            Map.entry("PRISE_EN_CHARGE", "PRISE_EN_CHARGE"), Map.entry("RENDRE_LA_MAIN", "RENDRE_LA_MAIN"),
            Map.entry("RERUN_RUN", "RELANCE"), Map.entry("RERUN_PRODUCTION", "RELANCE"),
            Map.entry("START_RUN_NOW", "LANCEMENT_SANS_ATTENTE"), Map.entry("RESUME_PRODUCTION", "REPRISE"),
            Map.entry("FORCE_OK_RUN", "FORCAGE_OK"), Map.entry("SKIP_RUN", "SAUT"), Map.entry("HOLD_RUN", "RETENUE"),
            Map.entry("RELEASE_RUN", "LIBERATION"), Map.entry("ABORT_RUN", "ARRET"), Map.entry("ABORT_PRODUCTION", "ARRET"),
            Map.entry("ABANDON_DERNIER_ESSAI", "ABANDON_DERNIER_ESSAI"), Map.entry("SAUT_PAR_BARRIERE", "SAUT_PAR_BARRIERE"));

    public static final int TAILLE_DEFAUT = 50;
    public static final int TAILLE_MAX = 200;

    public record Auteur(boolean systeme, String login, String nom) {
    }

    public record Entree(long id, Instant le, Auteur auteur, String action, IncidentsService.Reference cible, String motif,
                         String resultat) {
    }

    public record Page(List<Entree> entrees, String suivant) {
    }

    private final AuditLogRepository audit;
    private final ChainRepository chaines;
    private final ProductionRepository productions;
    private final RunRepository runs;
    private final JobRepository jobs;
    private final LecteurExecutions lecteur;
    private final ClockService clock;

    public JournalService(AuditLogRepository audit, ChainRepository chaines, ProductionRepository productions,
                          RunRepository runs, JobRepository jobs, LecteurExecutions lecteur, ClockService clock) {
        this.audit = audit;
        this.chaines = chaines;
        this.productions = productions;
        this.runs = runs;
        this.jobs = jobs;
        this.lecteur = lecteur;
        this.clock = clock;
    }

    /**
     * @param portees     portées lisibles ({@code PRODUCTION:READ}) : {@code "*"}, {@code ENV:<code>}, {@code APP:<id>}
     * @param depuis      nul = début de la journée en cours (fuseau du moteur)
     * @param environnement code d'environnement, nul = tous
     */
    @Transactional(readOnly = true)
    public Page lister(Set<String> portees, Instant depuis, String environnement, Long chainId, String curseur, Integer taille) {
        int n = taille == null ? TAILLE_DEFAUT : taille;
        if (n < 1 || n > TAILLE_MAX) {
            throw new RequeteInvalide("taille entre 1 et " + TAILLE_MAX);
        }
        Long avant = null;
        if (curseur != null && !curseur.isBlank()) {
            try {
                avant = Long.parseLong(curseur);
            } catch (NumberFormatException e) {
                throw new RequeteInvalide("Curseur invalide");
            }
        }
        Instant borne = depuis != null ? depuis : clock.today().atStartOfDay(clock.zone()).toInstant();
        Long idMax = avant;
        Specification<AuditLog> spec = (root, query, cb) -> {
            List<Predicate> et = new ArrayList<>();
            et.add(root.get("action").in(ACTIONS.keySet()));
            et.add(cb.greaterThanOrEqualTo(root.get("ts"), borne));
            if (idMax != null) {
                et.add(cb.lessThan(root.get("id"), idMax));
            }
            if (environnement != null) {
                et.add(cb.equal(root.get("environmentCode"), environnement));
            }
            if (chainId != null) {
                et.add(cb.equal(root.get("chainId"), chainId));
            }
            if (!portees.contains("*")) {
                Set<String> envs = new HashSet<>();
                Set<Long> apps = new HashSet<>();
                for (String p : portees) {
                    if (p.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                        envs.add(p.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length()));
                    } else if (p.startsWith(CodeDroit.PREFIXE_APPLICATION)) {
                        try {
                            apps.add(Long.parseLong(p.substring(CodeDroit.PREFIXE_APPLICATION.length())));
                        } catch (NumberFormatException e) {
                            // portée illisible : ignorée
                        }
                    }
                }
                List<Predicate> ou = new ArrayList<>();
                if (!envs.isEmpty()) {
                    ou.add(root.get("environmentCode").in(envs));
                }
                if (!apps.isEmpty()) {
                    ou.add(root.get("chainId").in(apps));
                }
                et.add(ou.isEmpty() ? cb.disjunction() : cb.or(ou.toArray(new Predicate[0])));
            }
            return cb.and(et.toArray(new Predicate[0]));
        };
        List<AuditLog> lues = audit.findAll(spec, PageRequest.of(0, n + 1, Sort.by(Sort.Direction.DESC, "id"))).getContent();
        boolean encore = lues.size() > n;
        List<AuditLog> page = encore ? lues.subList(0, n) : lues;
        List<Entree> entrees = cibles(page);
        return new Page(entrees, encore ? String.valueOf(page.get(page.size() - 1).getId()) : null);
    }

    private record Ids(Long runId, Long productionId) {
    }

    private static Ids ids(AuditLog a) {
        Long run = a.getRunId();
        Long production = a.getProductionId();
        String[] t = a.getTarget() == null ? new String[0] : a.getTarget().trim().split(" ");
        if (t.length == 2) {
            try {
                long id = Long.parseLong(t[1]);
                if (run == null && "run".equals(t[0])) {
                    run = id;
                } else if (production == null && "production".equals(t[0])) {
                    production = id;
                }
            } catch (NumberFormatException e) {
                // cible sans identifiant : rien à en tirer
            }
        }
        return new Ids(run, production);
    }

    /** Références des entrées en lectures groupées (runs et productions en base, puis dans le magasin). */
    private List<Entree> cibles(List<AuditLog> page) {
        Map<Long, Ids> parEntree = new HashMap<>();
        Set<Long> idsRuns = new HashSet<>();
        Set<Long> idsProductions = new HashSet<>();
        Set<Long> idsChaines = new HashSet<>();
        for (AuditLog a : page) {
            Ids i = ids(a);
            parEntree.put(a.getId(), i);
            if (i.runId() != null) {
                idsRuns.add(i.runId());
            }
            if (i.productionId() != null) {
                idsProductions.add(i.productionId());
            }
            if (a.getChainId() != null) {
                idsChaines.add(a.getChainId());
            }
        }
        Map<Long, Long> jobDuRun = new HashMap<>();
        Map<Long, Long> productionDuRun = new HashMap<>();
        for (Run r : runs.findAllById(idsRuns)) {
            jobDuRun.put(r.getId(), r.getJob().getId());
            productionDuRun.put(r.getId(), r.getProduction().getId());
        }
        idsProductions.addAll(productionDuRun.values());
        Map<Long, LocalDate> dateDe = new HashMap<>();
        for (Production p : productions.findAllById(idsProductions)) {
            dateDe.put(p.getId(), p.getDateProduction());
        }
        if (lecteur.actif()) {
            for (Long id : idsProductions) {
                if (!dateDe.containsKey(id)) {
                    lecteur.production(id).ifPresent(v -> {
                        dateDe.put(v.id(), v.date());
                        for (RunVue r : v.runs()) {
                            if (idsRuns.contains(r.id())) {
                                jobDuRun.put(r.id(), r.jobId());
                                productionDuRun.put(r.id(), v.id());
                            }
                        }
                    });
                }
            }
        }
        Map<Long, Chain> parChaine = new HashMap<>();
        chaines.findAllById(idsChaines).forEach(c -> parChaine.put(c.getId(), c));
        Map<Long, String> nomDuJob = new HashMap<>();
        jobs.findAllById(new HashSet<>(jobDuRun.values())).forEach(j -> nomDuJob.put(j.getId(), j.getName()));

        List<Entree> entrees = new ArrayList<>();
        for (AuditLog a : page) {
            Ids i = parEntree.get(a.getId());
            Long production = i.productionId() != null ? i.productionId() : productionDuRun.get(i.runId());
            Long job = i.runId() == null ? null : jobDuRun.get(i.runId());
            Chain c = a.getChainId() == null ? null : parChaine.get(a.getChainId());
            IncidentsService.Reference ref = new IncidentsService.Reference(c == null ? null : c.getEnvironmentId(),
                    a.getEnvironmentCode(), a.getChainId(), c == null ? null : c.getName(), job,
                    job == null ? null : nomDuJob.get(job), production, production == null ? null : dateDe.get(production));
            Auteur auteur = a.isSysteme() ? new Auteur(true, null, null) : new Auteur(false, a.getWho(), a.getWho());
            entrees.add(new Entree(a.getId(), a.getTs(), auteur, ACTIONS.get(a.getAction()), ref, a.getMotif(), null));
        }
        return entrees;
    }
}
