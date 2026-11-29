package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.lecture.InstantaneMagasin;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.web.RequeteInvalide;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Historique de l'écran Exploitation (#267) : un résultat par date de production, jours sans production compris, en une
 * lecture (remplace 30 appels à {@code /productions/summary}). Unité : la production (avec {@code jobId} : le dernier run du
 * job dans chaque production). Archive agrégée en SQL, plus le magasin (mode redis) qui l'emporte sur l'archive.
 */
@Service
public class HistoriqueService {

    public static final int JOURS_MAX = 92;

    public record ChangementVersion(String application, String version) {
    }

    public record Jour(LocalDate date, String etat, int total, int ok, int ko, int arretes, int sautes, int enCours,
                       int reprisLeJourMeme, boolean nonBasculee, ChangementVersion changementVersion) {
    }

    private static final Set<ProductionStatus> TOUJOURS_OUVERTS =
            EnumSet.of(ProductionStatus.PENDING, ProductionStatus.RUNNING, ProductionStatus.DONE_KO, ProductionStatus.ABORTED);
    private static final Set<RunStatus> ECHECS = EnumSet.of(RunStatus.DONE_KO, RunStatus.ABORTED);
    private static final List<String> REPRISES = List.of("RESUME_PRODUCTION", "RERUN_PRODUCTION", "RERUN_RUN", "FORCE_OK_RUN");

    /** Compteurs d'un jour : ok, ko, arrêtés, sautés, en cours. */
    private static final class Cumul {
        final int[] n = new int[5];

        void ajouter(String statut, int nombre) {
            switch (statut) {
                case "DONE_OK" -> n[0] += nombre;
                case "DONE_KO" -> n[1] += nombre;
                case "ABORTED" -> n[2] += nombre;
                case "SKIPPED" -> n[3] += nombre;
                default -> n[4] += nombre;
            }
        }
    }

    private final ProductionRepository productions;
    private final RunRepository runs;
    private final ChainRepository chaines;
    private final ChainVersionRepository versions;
    private final JobRepository jobs;
    private final AuditLogRepository audit;
    private final InstantaneMagasin magasin;
    private final ClockService clock;

    public HistoriqueService(ProductionRepository productions, RunRepository runs, ChainRepository chaines,
                             ChainVersionRepository versions, JobRepository jobs, AuditLogRepository audit,
                             InstantaneMagasin magasin, ClockService clock) {
        this.productions = productions;
        this.runs = runs;
        this.chaines = chaines;
        this.versions = versions;
        this.jobs = jobs;
        this.audit = audit;
        this.magasin = magasin;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<Jour> historique(LocalDate du, LocalDate au, Long environmentId, Long chainId, Long jobId,
                                 Predicate<Chain> lisible) {
        if (du == null || au == null || au.isBefore(du)) {
            throw new RequeteInvalide("Période invalide : du et au obligatoires, au postérieur ou égal à du");
        }
        if (ChronoUnit.DAYS.between(du, au) + 1 > JOURS_MAX) {
            throw new RequeteInvalide("Période limitée à " + JOURS_MAX + " jours");
        }
        Long chaineDuJob = null;
        if (jobId != null) {
            chaineDuJob = jobs.findById(jobId).map(j -> j.getChainId()).orElse(-1L);
        }
        Long chaineVoulue = chaineDuJob != null ? chaineDuJob : chainId;
        Map<Long, Chain> portee = new HashMap<>();
        for (Chain c : chaines.findAll()) {
            if ((environmentId == null || environmentId.equals(c.getEnvironmentId()))
                    && (chaineVoulue == null || chaineVoulue.equals(c.getId())) && lisible.test(c)) {
                portee.put(c.getId(), c);
            }
        }
        if (chainId != null && chaineDuJob != null && !chainId.equals(chaineDuJob)) {
            portee.clear(); // job d'une autre application
        }

        Map<LocalDate, Cumul> cumuls = new TreeMap<>();
        for (LocalDate d = du; !d.isAfter(au); d = d.plusDays(1)) {
            cumuls.put(d, new Cumul());
        }
        List<ProductionVue> actives = magasin.productions().stream()
                .filter(v -> portee.containsKey(v.chaineId()) && !v.date().isBefore(du) && !v.date().isAfter(au)).toList();
        Set<Long> dansLeMagasin = actives.stream().map(ProductionVue::id).collect(Collectors.toSet());
        if (!portee.isEmpty()) {
            if (jobId == null) {
                for (Object[] l : productions.parJourEtStatut(du, au, portee.keySet(),
                        dansLeMagasin.isEmpty() ? List.of(-1L) : dansLeMagasin)) {
                    cumuls.get((LocalDate) l[0]).ajouter(((ProductionStatus) l[1]).name(), ((Number) l[2]).intValue());
                }
                actives.forEach(v -> cumuls.get(v.date()).ajouter(v.statut().name(), 1));
            } else {
                cumulerLeJob(jobId, du, au, actives, dansLeMagasin, cumuls);
            }
        }

        Set<LocalDate> nonBasculees = nonBasculees(du, au, portee.keySet(), actives, dansLeMagasin);
        Map<LocalDate, Integer> repris = reprisLeJourMeme(du, au, portee.keySet(), actives);
        Map<LocalDate, ChangementVersion> changements = changements(du, au, portee);

        List<Jour> jours = new ArrayList<>();
        cumuls.forEach((d, c) -> {
            int total = c.n[0] + c.n[1] + c.n[2] + c.n[3] + c.n[4];
            String etat = total == 0 ? "AUCUNE" : c.n[1] > 0 ? "KO" : c.n[2] > 0 ? "ARRETE" : c.n[4] > 0 ? "EN_COURS" : "OK";
            jours.add(new Jour(d, etat, total, c.n[0], c.n[1], c.n[2], c.n[3], c.n[4], repris.getOrDefault(d, 0),
                    nonBasculees.contains(d), changements.get(d)));
        });
        return jours;
    }

    /** Dernier run du job dans chaque production (une relance d'étape en mode postgres crée un nouveau run). */
    private void cumulerLeJob(long jobId, LocalDate du, LocalDate au, List<ProductionVue> actives, Set<Long> dansLeMagasin,
                              Map<LocalDate, Cumul> cumuls) {
        Map<Long, Object[]> dernier = new HashMap<>(); // production -> [runId, date, statut]
        for (Object[] l : runs.duJobEntre(jobId, du, au)) {
            long production = ((Number) l[1]).longValue();
            if (dansLeMagasin.contains(production)) {
                continue;
            }
            long run = ((Number) l[0]).longValue();
            Object[] avant = dernier.get(production);
            if (avant == null || (long) avant[0] < run) {
                dernier.put(production, new Object[]{run, l[2], ((RunStatus) l[4]).name()});
            }
        }
        for (ProductionVue v : actives) {
            for (RunVue r : v.runs()) {
                if (r.jobId() == jobId) {
                    Object[] avant = dernier.get(v.id());
                    if (avant == null || (long) avant[0] < r.id()) {
                        dernier.put(v.id(), new Object[]{r.id(), v.date(), r.statut().name()});
                    }
                }
            }
        }
        for (Object[] d : dernier.values()) {
            String statut = (String) d[2];
            // un run en attente ou retenu compte « en cours », comme une production PENDING
            cumuls.get((LocalDate) d[1]).ajouter(statut, 1);
        }
    }

    /** Dates passées de la période qui ont encore une production ouverte (sens de {@code datesNonBasculees}). */
    private Set<LocalDate> nonBasculees(LocalDate du, LocalDate au, Set<Long> portee, List<ProductionVue> actives,
                                        Set<Long> dansLeMagasin) {
        LocalDate aujourdhui = clock.today();
        Set<LocalDate> dates = new HashSet<>();
        if (portee.isEmpty()) {
            return dates;
        }
        for (Object[] l : productions.ouvertesParProduction(TOUJOURS_OUVERTS, ECHECS)) {
            LocalDate d = (LocalDate) l[2];
            if (portee.contains(((Number) l[0]).longValue()) && !dansLeMagasin.contains(((Number) l[1]).longValue())
                    && !d.isBefore(du) && !d.isAfter(au) && d.isBefore(aujourdhui)) {
                dates.add(d);
            }
        }
        for (ProductionVue v : actives) {
            boolean echec = v.runs().stream().anyMatch(r -> ECHECS.contains(r.statut()));
            if (v.date().isBefore(aujourdhui)
                    && (TOUJOURS_OUVERTS.contains(v.statut()) || (v.statut() == ProductionStatus.DONE_OK && echec))) {
                dates.add(v.date());
            }
        }
        return dates;
    }

    /**
     * Productions DONE_OK de la date qui ont été reprises, relancées ou forcées le jour même (fuseau du moteur). Les gestes
     * antérieurs à V51 sur un run (forçage) n'ont pas de production dans l'audit : ils ne comptent pas.
     */
    private Map<LocalDate, Integer> reprisLeJourMeme(LocalDate du, LocalDate au, Set<Long> portee, List<ProductionVue> actives) {
        Map<LocalDate, Integer> m = new HashMap<>();
        if (portee.isEmpty()) {
            return m;
        }
        ZoneId zone = clock.zone();
        Map<Long, Set<LocalDate>> joursDuGeste = new HashMap<>();
        for (Object[] l : audit.reprisesEntre(REPRISES, du.atStartOfDay(zone).toInstant(),
                au.plusDays(1).atStartOfDay(zone).toInstant())) {
            Long production = (Long) l[2];
            String cible = (String) l[1];
            if (production == null && cible != null && cible.startsWith("production ")) {
                try {
                    production = Long.parseLong(cible.substring("production ".length()).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            if (production != null) {
                joursDuGeste.computeIfAbsent(production, k -> new HashSet<>())
                        .add(((Instant) l[0]).atZone(zone).toLocalDate());
            }
        }
        if (joursDuGeste.isEmpty()) {
            return m;
        }
        Map<Long, ProductionVue> dansLeMagasin = new HashMap<>();
        actives.forEach(v -> dansLeMagasin.put(v.id(), v));
        List<Production> archivees = productions.findAllById(joursDuGeste.keySet().stream()
                .filter(id -> !dansLeMagasin.containsKey(id)).toList());
        for (Production p : archivees) {
            if (portee.contains(p.getChain().getId()) && p.getStatus() == ProductionStatus.DONE_OK
                    && joursDuGeste.get(p.getId()).contains(p.getDateProduction())) {
                m.merge(p.getDateProduction(), 1, Integer::sum);
            }
        }
        for (ProductionVue v : dansLeMagasin.values()) {
            if (joursDuGeste.containsKey(v.id()) && v.statut() == ProductionStatus.DONE_OK
                    && joursDuGeste.get(v.id()).contains(v.date())) {
                m.merge(v.date(), 1, Integer::sum);
            }
        }
        return m;
    }

    /** Dernière version publiée chaque jour dans la portée (jour de publication, fuseau du moteur). */
    private Map<LocalDate, ChangementVersion> changements(LocalDate du, LocalDate au, Map<Long, Chain> portee) {
        Map<LocalDate, ChangementVersion> m = new HashMap<>();
        if (portee.isEmpty()) {
            return m;
        }
        ZoneId zone = clock.zone();
        for (Object[] l : versions.publieesEntre(du.atStartOfDay(zone).toInstant(), au.plusDays(1).atStartOfDay(zone).toInstant(),
                portee.keySet())) {
            Chain c = portee.get(((Number) l[0]).longValue());
            m.put(((Instant) l[2]).atZone(zone).toLocalDate(), new ChangementVersion(c.getName(), "V" + l[1]));
        }
        return m;
    }
}
