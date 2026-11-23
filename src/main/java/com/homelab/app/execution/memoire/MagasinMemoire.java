package com.homelab.app.execution.memoire;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.MagasinAgents.Lancement;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.MagasinAgents.RunRef;
import com.homelab.app.execution.ResultatTransition;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Magasin en mémoire (tests seulement : {@code scheduler.moteur.mode=redis} et {@code scheduler.moteur.magasin=memoire}).
 * Un verrou par production donne les mêmes garanties d'atomicité qu'un script Redis.
 */
@Component
@ConditionalOnExpression("'${scheduler.moteur.mode:postgres}'=='redis' and '${scheduler.moteur.magasin:redis}'=='memoire'")
public class MagasinMemoire implements MagasinExecutions, com.homelab.app.execution.MagasinAgents {

    private final Map<Long, EtatProduction> productions = new ConcurrentHashMap<>();
    private final Map<Long, Map<Long, EtatRun>> runs = new ConcurrentHashMap<>();
    private final Map<String, Long> uniques = new ConcurrentHashMap<>();
    private final Map<String, Integer> dernieres = new ConcurrentHashMap<>();
    private final Map<Long, Set<Long>> actives = new ConcurrentHashMap<>();
    private final Map<Long, ReentrantLock> verrous = new ConcurrentHashMap<>();
    private final List<Evenement> flux = new ArrayList<>();
    /** Productions à évaluer : id -> date prévue (ms, 0 si non anticipée). */
    private final Map<Long, Long> aEvaluer = new ConcurrentHashMap<>();
    /** Files de prêts par type (score, puis ordre d'insertion). Verrou {@link #pret} avant tout verrou de production. */
    private final Map<JobType, java.util.TreeSet<Entree>> files = new java.util.EnumMap<>(JobType.class);
    private final Object pret = new Object();
    private long ordre;
    private final java.util.concurrent.atomic.AtomicLong sequenceJeton = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger k8sEnCours = new java.util.concurrent.atomic.AtomicInteger();
    /** Jeton de prise par "production:run". */
    private final Map<String, String> jetons = new ConcurrentHashMap<>();
    /** Score de file et instant de mise en file (ms) par "production:run". */
    private final Map<String, long[]> rangs = new ConcurrentHashMap<>();
    /** Production des runs RUNNING (correspondance run -> production). */
    private final Map<Long, Long> runProd = new ConcurrentHashMap<>();
    /** Échéances de retry : (instant ms, ordre, production, run), plus petit instant d'abord. */
    private final java.util.concurrent.ConcurrentSkipListSet<Entree> retries = new java.util.concurrent.ConcurrentSkipListSet<>();
    private final java.util.concurrent.atomic.AtomicLong ordreRetry = new java.util.concurrent.atomic.AtomicLong();
    /** Instant de prise (ms) des runs pris et pas encore démarrés, par "production:run". */
    private final Map<String, Long> instantsDePrise = new ConcurrentHashMap<>();
    /** Messages d'erreur d'application par production (le premier est conservé). */
    private final Map<Long, String> erreurs = new ConcurrentHashMap<>();
    /** Productions clôturées, dans l'ordre. */
    private final List<Long> archive = java.util.Collections.synchronizedList(new ArrayList<>());
    /** Références de sortie par "production:run". */
    private final Map<String, String> sorties = new ConcurrentHashMap<>();
    private volatile boolean nonAcquitte;

    /** Tests : le démarrage n'est jamais acquitté (comme un WAIT sans réplica). */
    public void simulerNonAcquittement(boolean v) {
        this.nonAcquitte = v;
    }

    /** Entrée d'une file de prêts. */
    private record Entree(long score, long ordre, long productionId, long runId) implements Comparable<Entree> {
        @Override
        public int compareTo(Entree o) {
            int c = Long.compare(score, o.score);
            return c != 0 ? c : Long.compare(ordre, o.ordre);
        }
    }

    private ReentrantLock verrou(long productionId) {
        return verrous.computeIfAbsent(productionId, id -> new ReentrantLock());
    }

    @Override
    public long creerProduction(EtatProduction p, List<EtatRun> liste) {
        MagasinExecutions.verifierDetails(liste);
        Long existant = uniques.putIfAbsent(p.chaineId() + ":" + p.date() + ":" + p.occurrence(), p.id());
        if (existant != null) {
            return existant;
        }
        ReentrantLock v = verrou(p.id());
        v.lock();
        try {
            Map<Long, EtatRun> parId = new ConcurrentHashMap<>();
            liste.forEach(r -> parId.put(r.id(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(),
                    r.statut(), r.tentative(), r.debut(), r.fin(), vide(r.instance()), r.code(), vide(r.motif()),
                    r.sauteParOperateur(), vide(r.details()))));
            runs.put(p.id(), parId);
            productions.put(p.id(), p);
            dernieres.merge(p.chaineId() + ":" + p.date(), p.occurrence(), Math::max);
            actives.computeIfAbsent(p.chaineId(), c -> ConcurrentHashMap.newKeySet()).add(p.id());
            aEvaluer.put(p.id(), p.prevueLe() == null ? 0L : p.prevueLe().toEpochMilli());
        } finally {
            v.unlock();
        }
        return p.id();
    }

    /**
     * Pour les tests seulement : vide l'ensemble des productions actives de la chaîne. La clôture d'une production
     * (retrait des actives) n'existe qu'au lot 5 ; d'ici là, un test qui veut une chaîne inactive passe par ici.
     */
    public void retirerActives(long chaineId) {
        actives.remove(chaineId);
    }

    @Override
    public OptionalInt derniereOccurrence(long chaineId, LocalDate date) {
        Integer d = dernieres.get(chaineId + ":" + date);
        return d == null ? OptionalInt.empty() : OptionalInt.of(d);
    }

    @Override
    public OptionalLong idProduction(long chaineId, LocalDate date, int occurrence) {
        Long id = uniques.get(chaineId + ":" + date + ":" + occurrence);
        return id == null ? OptionalLong.empty() : OptionalLong.of(id);
    }

    @Override
    public boolean chaineActive(long chaineId) {
        return !actives.getOrDefault(chaineId, Set.of()).isEmpty();
    }

    @Override
    public Optional<EtatProduction> production(long productionId) {
        return Optional.ofNullable(productions.get(productionId));
    }

    @Override
    public Optional<EtatRun> run(long productionId, long runId) {
        return Optional.ofNullable(runs.getOrDefault(productionId, Map.of()).get(runId));
    }

    @Override
    public List<EtatRun> runs(long productionId) {
        return runs.getOrDefault(productionId, Map.of()).values().stream()
                .sorted(java.util.Comparator.comparingLong(EtatRun::id)).toList();
    }

    @Override
    public ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible,
                                         Map<String, String> champs) {
        MagasinExecutions.verifierChamps(champs);
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            if (r == null) {
                return ResultatTransition.ABSENTE;
            }
            if (r.statut() != attendu) {
                return ResultatTransition.PERDUE;
            }
            parId.put(runId, appliquer(r, cible, champs));
            publier(productionId, runId, cible);
            return ResultatTransition.FAITE;
        } finally {
            v.unlock();
        }
    }

    private static EtatRun appliquer(EtatRun r, RunStatus cible, Map<String, String> c) {
        return new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), cible,
                c.containsKey("tentative") ? Integer.parseInt(c.get("tentative")) : r.tentative(),
                c.containsKey("debut") ? Instant.parse(c.get("debut")) : r.debut(),
                c.containsKey("fin") ? Instant.parse(c.get("fin")) : r.fin(),
                c.containsKey("instance") ? vide(c.get("instance")) : r.instance(),
                c.containsKey("code") ? Integer.valueOf(c.get("code")) : r.code(),
                c.containsKey("motif") ? vide(c.get("motif")) : r.motif(), r.sauteParOperateur(),
                c.containsKey("details") ? vide(c.get("details")) : r.details());
    }

    private static String vide(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private void publier(long productionId, long runId, RunStatus statut) {
        synchronized (flux) {
            flux.add(new Evenement((flux.size() + 1) + "-0", productionId, runId, statut));
        }
    }

    @Override
    public boolean preparer(long productionId, long runId, long score, Instant maintenant) {
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatRun r = parId == null ? null : parId.get(runId);
                if (r == null || r.statut() != RunStatus.WAITING) {
                    return false;
                }
                parId.put(runId, appliquer(r, RunStatus.PENDING, Map.of()));
                files.computeIfAbsent(r.type(), t -> new java.util.TreeSet<>()).add(new Entree(score, ordre++, productionId, runId));
                rangs.put(productionId + ":" + runId, new long[]{score, maintenant.toEpochMilli()});
                publier(productionId, runId, RunStatus.PENDING);
                return true;
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public List<Long> aEvaluer(Instant maintenant, int n) {
        long limite = maintenant.toEpochMilli();
        return aEvaluer.entrySet().stream().filter(e -> e.getValue() <= limite)
                .sorted(Map.Entry.<Long, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .limit(n).map(Map.Entry::getKey).toList();
    }

    @Override
    public void evaluee(long productionId) {
        aEvaluer.remove(productionId);
    }

    @Override
    public void reinscrire(long productionId, Instant a) {
        aEvaluer.merge(productionId, a.toEpochMilli(), Math::min);
    }

    @Override
    public List<Long> enFile(JobType type) {
        synchronized (pret) {
            return files.getOrDefault(type, new java.util.TreeSet<>()).stream().map(Entree::runId).toList();
        }
    }

    @Override
    public List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance, Instant maintenant) {
        int n = Math.min(max, placesLibres);
        boolean k8s = type == JobType.K8S_JOB;
        List<Prise> prises = new ArrayList<>();
        synchronized (pret) {
            if (k8s && limiteGlobale > 0) {
                n = Math.min(n, limiteGlobale - k8sEnCours.get());
            }
            java.util.TreeSet<Entree> file = files.get(type);
            while (file != null && prises.size() < n && !file.isEmpty()) {
                Entree e = file.pollFirst();
                ReentrantLock v = verrou(e.productionId());
                v.lock();
                try {
                    Map<Long, EtatRun> parId = runs.get(e.productionId());
                    EtatRun r = parId == null ? null : parId.get(e.runId());
                    if (r == null || r.statut() != RunStatus.PENDING) {
                        continue;
                    }
                    String jeton = instance + ":" + sequenceJeton.incrementAndGet();
                    jetons.put(e.productionId() + ":" + e.runId(), jeton);
                    instantsDePrise.put(e.productionId() + ":" + e.runId(), maintenant.toEpochMilli());
                    prises.add(new Prise(e.productionId(), e.runId(), jeton));
                } finally {
                    v.unlock();
                }
            }
            if (k8s) {
                k8sEnCours.addAndGet(prises.size());
            }
        }
        return prises;
    }

    @Override
    public List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant) {
        List<ResultatDemarrage> res = new ArrayList<>(prises.size());
        for (Prise p : prises) {
            res.add(demarrerUn(p.productionId(), p.runId(), p.jeton(), maintenant));
        }
        return res;
    }

    private ResultatDemarrage demarrerUn(long productionId, long runId, String jeton, Instant maintenant) {
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            String cle = productionId + ":" + runId;
            if (r == null || r.statut() != RunStatus.PENDING || jeton == null || !jeton.equals(jetons.get(cle))) {
                return new ResultatDemarrage(ResultatDemarrage.Issue.PERDU, 0);
            }
            jetons.remove(cle);
            instantsDePrise.remove(cle);
            productions.computeIfPresent(productionId, (id, p) -> p.statut() == ProductionStatus.PENDING
                    ? new EtatProduction(p.id(), p.chaineId(), p.date(), p.occurrence(), ProductionStatus.RUNNING,
                            p.versionChaine(), p.prevueLe())
                    : p);
            long[] rang = rangs.get(cle);
            long retard = rang == null ? 0 : Math.max(0, maintenant.toEpochMilli() - rang[1]);
            parId.put(runId, new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.RUNNING,
                    r.tentative() + 1, maintenant, r.fin(), jeton.substring(0, jeton.lastIndexOf(':')), r.code(), r.motif(),
                    r.sauteParOperateur(), r.details()));
            runProd.put(runId, productionId);
            publier(productionId, runId, RunStatus.RUNNING);
            if (!nonAcquitte) {
                return new ResultatDemarrage(ResultatDemarrage.Issue.DEMARRE, retard);
            }
        } finally {
            v.unlock();
        }
        remettreEnFile(productionId, runId, jeton.substring(0, jeton.lastIndexOf(':')), maintenant);
        return new ResultatDemarrage(ResultatDemarrage.Issue.NON_ACQUITTE, 0);
    }

    @Override
    public boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant) {
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatRun r = parId == null ? null : parId.get(runId);
                if (r == null || r.statut() != RunStatus.RUNNING || instance == null || !instance.equals(r.instance())) {
                    return false;
                }
                parId.put(runId, new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.PENDING,
                        r.tentative() - 1, null, r.fin(), null, r.code(), r.motif(), r.sauteParOperateur(), r.details()));
                runProd.remove(runId);
                long[] rang = rangs.get(productionId + ":" + runId);
                files.computeIfAbsent(r.type(), t -> new java.util.TreeSet<>())
                        .add(new Entree(rang == null ? 0 : rang[0], ordre++, productionId, runId));
                if (r.type() == JobType.K8S_JOB) {
                    k8sEnCours.updateAndGet(c -> Math.max(0, c - 1));
                }
                publier(productionId, runId, RunStatus.PENDING);
                return true;
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public ResultatTransition terminer(long productionId, long runId, Integer tentative, RunStatus cible, Integer code,
                                       String details, Instant maintenant) {
        verifierFin(cible, details);
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            if (r == null) {
                return ResultatTransition.ABSENTE;
            }
            if (r.statut() != RunStatus.RUNNING || (tentative != null && r.tentative() != tentative)) {
                return ResultatTransition.PERDUE;
            }
            parId.put(runId, new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), cible, r.tentative(),
                    r.debut(), maintenant, r.instance(), code, r.motif(), r.sauteParOperateur(), vide(details)));
            sortirDeRunning(r);
            aEvaluer.put(productionId, 0L);
            publier(productionId, runId, cible);
            return ResultatTransition.FAITE;
        } finally {
            v.unlock();
        }
    }

    /** Effets communs d'une sortie de RUNNING : place K8S rendue, correspondance run -> production retirée. */
    private void sortirDeRunning(EtatRun r) {
        runProd.remove(r.id());
        if (r.type() == JobType.K8S_JOB) {
            k8sEnCours.updateAndGet(c -> Math.max(0, c - 1));
        }
    }

    private static void verifierFin(RunStatus cible, String details) {
        if (cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO) {
            throw new IllegalArgumentException("Statut de fin attendu (DONE_OK ou DONE_KO) : " + cible);
        }
        if (details != null && details.length() > EtatRun.DETAILS_MAX) {
            throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
        }
    }

    @Override
    public ResultatTransition planifierRetry(long productionId, long runId, int tentative, Integer code, String details,
                                             Instant maintenant, Instant prochainEssai) {
        if (details != null && details.length() > EtatRun.DETAILS_MAX) {
            throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
        }
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            if (r == null) {
                return ResultatTransition.ABSENTE;
            }
            if (r.statut() != RunStatus.RUNNING || r.tentative() != tentative) {
                return ResultatTransition.PERDUE;
            }
            parId.put(runId, new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.PENDING,
                    r.tentative(), r.debut(), null, r.instance(), code, r.motif(), r.sauteParOperateur(), vide(details)));
            sortirDeRunning(r);
            retries.add(new Entree(prochainEssai.toEpochMilli(), ordreRetry.incrementAndGet(), productionId, runId));
            publier(productionId, runId, RunStatus.PENDING);
            return ResultatTransition.FAITE;
        } finally {
            v.unlock();
        }
    }

    @Override
    public int relancerRetries(Instant maintenant, int n) {
        int remis = 0;
        synchronized (pret) {
            Entree e;
            while (remis < n && (e = retries.pollFirst()) != null) {
                if (e.score() > maintenant.toEpochMilli()) {
                    retries.add(e);
                    break;
                }
                ReentrantLock v = verrou(e.productionId());
                v.lock();
                try {
                    Map<Long, EtatRun> parId = runs.get(e.productionId());
                    EtatRun r = parId == null ? null : parId.get(e.runId());
                    if (r == null || r.statut() != RunStatus.PENDING) {
                        continue;
                    }
                    String cle = e.productionId() + ":" + e.runId();
                    long[] rang = rangs.get(cle);
                    long score = rang == null ? 0 : rang[0];
                    rangs.put(cle, new long[]{score, maintenant.toEpochMilli()});
                    files.computeIfAbsent(r.type(), t -> new java.util.TreeSet<>())
                            .add(new Entree(score, ordre++, e.productionId(), e.runId()));
                    remis++;
                } finally {
                    v.unlock();
                }
            }
        }
        return remis;
    }

    @Override
    public OptionalLong productionDuRun(long runId) {
        Long p = runProd.get(runId);
        return p == null ? OptionalLong.empty() : OptionalLong.of(p);
    }

    @Override
    public boolean referencerSiRunning(long productionId, long runId, String sortie) {
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            if (r == null || r.statut() != RunStatus.RUNNING) {
                return false;
            }
            sorties.put(productionId + ":" + runId, sortie);
            return true;
        } finally {
            v.unlock();
        }
    }

    @Override
    public int reprendrePrisesPerimees(Instant maintenant, long delaiMs, int n) {
        long seuil = maintenant.toEpochMilli() - delaiMs;
        int remis = 0;
        synchronized (pret) {
            List<String> perimees = instantsDePrise.entrySet().stream().filter(e -> e.getValue() <= seuil)
                    .sorted(Map.Entry.comparingByValue()).limit(n).map(Map.Entry::getKey).toList();
            for (String cle : perimees) {
                instantsDePrise.remove(cle);
                long productionId = Long.parseLong(cle.substring(0, cle.indexOf(':')));
                long runId = Long.parseLong(cle.substring(cle.indexOf(':') + 1));
                ReentrantLock v = verrou(productionId);
                v.lock();
                try {
                    Map<Long, EtatRun> parId = runs.get(productionId);
                    EtatRun r = parId == null ? null : parId.get(runId);
                    if (r == null || r.statut() != RunStatus.PENDING || jetons.remove(cle) == null) {
                        continue;
                    }
                    long[] rang = rangs.get(cle);
                    files.computeIfAbsent(r.type(), t -> new java.util.TreeSet<>())
                            .add(new Entree(rang == null ? 0 : rang[0], ordre++, productionId, runId));
                    if (r.type() == JobType.K8S_JOB) {
                        k8sEnCours.updateAndGet(c -> Math.max(0, c - 1));
                    }
                    remis++;
                } finally {
                    v.unlock();
                }
            }
        }
        return remis;
    }

    @Override
    public boolean cloturer(long productionId, ProductionStatus cible, Instant maintenant) {
        verifierCloture(cible);
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            EtatProduction p = productions.get(productionId);
            if (p == null || (p.statut() != ProductionStatus.PENDING && p.statut() != ProductionStatus.RUNNING)) {
                return false;
            }
            for (EtatRun r : runs.getOrDefault(productionId, Map.of()).values()) {
                if (r.statut() == RunStatus.WAITING || r.statut() == RunStatus.PENDING || r.statut() == RunStatus.RUNNING
                        || r.statut() == RunStatus.HELD) {
                    return false;
                }
            }
            productions.put(productionId, new EtatProduction(p.id(), p.chaineId(), p.date(), p.occurrence(), cible,
                    p.versionChaine(), p.prevueLe()));
            Set<Long> actives = this.actives.get(p.chaineId());
            if (actives != null) {
                actives.remove(productionId);
            }
            aEvaluer.remove(productionId);
            archive.add(productionId);
            return true;
        } finally {
            v.unlock();
        }
    }

    private static void verifierCloture(ProductionStatus cible) {
        if (cible != ProductionStatus.DONE_OK && cible != ProductionStatus.DONE_KO) {
            throw new IllegalArgumentException("Statut de clôture attendu (DONE_OK ou DONE_KO) : " + cible);
        }
    }

    @Override
    public boolean marquerEnErreur(long productionId, String message) {
        if (message != null && message.length() > MESSAGE_ERREUR_MAX) {
            throw new IllegalArgumentException("message dépasse " + MESSAGE_ERREUR_MAX + " caractères");
        }
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            return productions.containsKey(productionId) && erreurs.putIfAbsent(productionId, message == null ? "" : message) == null;
        } finally {
            v.unlock();
        }
    }

    @Override
    public boolean enErreur(long productionId) {
        return erreurs.containsKey(productionId);
    }

    @Override
    public Optional<String> messageErreur(long productionId) {
        return Optional.ofNullable(erreurs.get(productionId)).filter(m -> !m.isEmpty());
    }

    @Override
    public List<Long> aArchiver() {
        synchronized (archive) {
            return List.copyOf(archive);
        }
    }

    @Override
    public int k8sEnCours() {
        return k8sEnCours.get();
    }

    @Override
    public List<Evenement> evenements(String apres, int n) {
        long depuis = Long.parseLong(apres.split("-")[0]);
        synchronized (flux) {
            return flux.stream().filter(e -> Long.parseLong(e.id().split("-")[0]) > depuis).limit(n).toList();
        }
    }

    // ------------------------------------------------------------------ agents (lot 13)

    /** Files de prêts par agent (même rang que les autres files). Verrou {@link #pret} avant tout verrou de production. */
    private final Map<Long, java.util.TreeSet<Entree>> filesAgent = new ConcurrentHashMap<>();
    /** Agent visé par le job d'un run prêt, par "production:run". */
    private final Map<String, Long> agentsCibles = new ConcurrentHashMap<>();
    /** Lancement figé sur un run, par "production:run" (conservé après la fin). */
    private final Map<String, Lancement> lancements = new ConcurrentHashMap<>();
    /** "production:run" par identifiant de lancement. */
    private final Map<String, String> parLancement = new ConcurrentHashMap<>();
    /** Runs remis à un agent ("production:run"), nettoyés des membres qui ne sont plus RUNNING pour lui à la lecture. */
    private final Map<Long, Set<String>> enCoursAgents = new ConcurrentHashMap<>();

    private static String cleRun(long productionId, long runId) {
        return productionId + ":" + runId;
    }

    @Override
    public boolean preparerPourAgent(long productionId, long runId, long score, long agentId, Instant maintenant) {
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatRun r = parId == null ? null : parId.get(runId);
                if (r == null || r.statut() != RunStatus.WAITING) {
                    return false;
                }
                parId.put(runId, appliquer(r, RunStatus.PENDING, Map.of()));
                filesAgent.computeIfAbsent(agentId, a -> new java.util.TreeSet<>()).add(new Entree(score, ordre++, productionId, runId));
                agentsCibles.put(cleRun(productionId, runId), agentId);
                rangs.put(cleRun(productionId, runId), new long[]{score, maintenant.toEpochMilli()});
                publier(productionId, runId, RunStatus.PENDING);
                return true;
            } finally {
                v.unlock();
            }
        }
    }

    /** Déplace les retries échus de la file commune des runs AGENT vers la file de leur agent. Sous {@link #pret}. */
    private void ventiler() {
        java.util.TreeSet<Entree> commune = files.get(JobType.AGENT);
        if (commune == null) {
            return;
        }
        for (Entree e : new ArrayList<>(commune)) {
            commune.remove(e);
            EtatRun r = run(e.productionId(), e.runId()).orElse(null);
            Long agent = agentsCibles.get(cleRun(e.productionId(), e.runId()));
            if (r != null && r.statut() == RunStatus.PENDING && agent != null) {
                filesAgent.computeIfAbsent(agent, a -> new java.util.TreeSet<>()).add(e);
            }
        }
    }

    private boolean pretPourAgent(Entree e, long agentId) {
        EtatRun r = run(e.productionId(), e.runId()).orElse(null);
        return r != null && r.statut() == RunStatus.PENDING
                && Long.valueOf(agentId).equals(agentsCibles.get(cleRun(e.productionId(), e.runId())));
    }

    @Override
    public List<RunRef> pretsPourAgent(long agentId, int n) {
        synchronized (pret) {
            ventiler();
            java.util.TreeSet<Entree> file = filesAgent.get(agentId);
            List<RunRef> res = new ArrayList<>();
            if (file == null) {
                return res;
            }
            for (Entree e : new ArrayList<>(file)) {
                if (!pretPourAgent(e, agentId)) {
                    file.remove(e);
                } else if (res.size() < n) {
                    res.add(new RunRef(e.productionId(), e.runId()));
                }
            }
            return res;
        }
    }

    @Override
    public List<RunRef> remettreAgentLot(long agentId, int runsMax, List<Remise> demandes, Instant maintenant) {
        List<RunRef> pris = new ArrayList<>();
        synchronized (pret) {
            ventiler();
            int places = runsMax - enCoursDeLAgent(agentId);
            for (Remise d : demandes) {
                if (places <= 0) {
                    break;
                }
                ReentrantLock v = verrou(d.productionId());
                v.lock();
                try {
                    Map<Long, EtatRun> parId = runs.get(d.productionId());
                    EtatRun r = parId == null ? null : parId.get(d.runId());
                    String cle = cleRun(d.productionId(), d.runId());
                    if (r == null || r.statut() != RunStatus.PENDING || !Long.valueOf(agentId).equals(agentsCibles.get(cle))
                            || retries.stream().anyMatch(x -> x.productionId() == d.productionId() && x.runId() == d.runId())) {
                        continue;
                    }
                    parId.put(d.runId(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.RUNNING,
                            r.tentative() + 1, maintenant, r.fin(), null, r.code(), r.motif(), r.sauteParOperateur(), r.details()));
                    retirerDesFiles(agentId, d.productionId(), d.runId());
                    lancements.put(cle, new Lancement(d.lancementId(), agentId, maintenant, null));
                    parLancement.put(d.lancementId(), cle);
                    enCoursAgents.computeIfAbsent(agentId, a -> ConcurrentHashMap.newKeySet()).add(cle);
                    runProd.put(d.runId(), d.productionId());
                    productions.computeIfPresent(d.productionId(), (id, p) -> p.statut() == ProductionStatus.PENDING
                            ? new EtatProduction(p.id(), p.chaineId(), p.date(), p.occurrence(), ProductionStatus.RUNNING,
                                    p.versionChaine(), p.prevueLe())
                            : p);
                    publier(d.productionId(), d.runId(), RunStatus.RUNNING);
                    pris.add(new RunRef(d.productionId(), d.runId()));
                    places--;
                } finally {
                    v.unlock();
                }
            }
            if (nonAcquitte && !pris.isEmpty()) {
                annulerRemises(agentId, demandes);
                return List.of();
            }
        }
        return pris;
    }

    private void retirerDesFiles(long agentId, long productionId, long runId) {
        java.util.TreeSet<Entree> file = filesAgent.get(agentId);
        if (file != null) {
            file.removeIf(e -> e.productionId() == productionId && e.runId() == runId);
        }
        java.util.TreeSet<Entree> commune = files.get(JobType.AGENT);
        if (commune != null) {
            commune.removeIf(e -> e.productionId() == productionId && e.runId() == runId);
        }
    }

    /** Remet PENDING (tentative - 1, lancement effacé, de nouveau dans la file) les runs de ces demandes remis sous leur lancement. */
    private void annulerRemises(long agentId, List<Remise> demandes) {
        for (Remise d : demandes) {
            ReentrantLock v = verrou(d.productionId());
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(d.productionId());
                EtatRun r = parId == null ? null : parId.get(d.runId());
                String cle = cleRun(d.productionId(), d.runId());
                Lancement l = lancements.get(cle);
                if (r == null || r.statut() != RunStatus.RUNNING || l == null || !l.lancementId().equals(d.lancementId())) {
                    continue;
                }
                parId.put(d.runId(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.PENDING,
                        Math.max(0, r.tentative() - 1), null, r.fin(), null, r.code(), r.motif(), r.sauteParOperateur(), r.details()));
                lancements.remove(cle);
                parLancement.remove(d.lancementId());
                Set<String> en = enCoursAgents.get(agentId);
                if (en != null) {
                    en.remove(cle);
                }
                runProd.remove(d.runId());
                long[] rang = rangs.get(cle);
                filesAgent.computeIfAbsent(agentId, a -> new java.util.TreeSet<>())
                        .add(new Entree(rang == null ? 0 : rang[0], ordre++, d.productionId(), d.runId()));
                publier(d.productionId(), d.runId(), RunStatus.PENDING);
            } finally {
                v.unlock();
            }
        }
    }

    private boolean remisA(long agentId, String cle) {
        String[] pr = cle.split(":");
        EtatRun r = run(Long.parseLong(pr[0]), Long.parseLong(pr[1])).orElse(null);
        Lancement l = lancements.get(cle);
        return r != null && r.statut() == RunStatus.RUNNING && l != null && l.agentId() == agentId;
    }

    @Override
    public int enCoursDeLAgent(long agentId) {
        Set<String> en = enCoursAgents.get(agentId);
        if (en == null) {
            return 0;
        }
        en.removeIf(cle -> !remisA(agentId, cle));
        return en.size();
    }

    @Override
    public int enAttenteDeLAgent(long agentId) {
        synchronized (pret) {
            java.util.TreeSet<Entree> file = filesAgent.get(agentId);
            return file == null ? 0 : file.size();
        }
    }

    @Override
    public Optional<Lancement> lancement(long productionId, long runId) {
        return Optional.ofNullable(lancements.get(cleRun(productionId, runId)));
    }

    @Override
    public Optional<RunRef> runDuLancement(String lancementId) {
        String cle = lancementId == null ? null : parLancement.get(lancementId);
        if (cle == null) {
            return Optional.empty();
        }
        String[] pr = cle.split(":");
        return Optional.of(new RunRef(Long.parseLong(pr[0]), Long.parseLong(pr[1])));
    }

    @Override
    public List<RunRef> remisSansRecu(long agentId, Instant avant) {
        List<RunRef> res = new ArrayList<>();
        enCoursDeLAgent(agentId);
        for (String cle : new ArrayList<>(enCoursAgents.getOrDefault(agentId, Set.of()))) {
            Lancement l = lancements.get(cle);
            if (l != null && l.recuLe() == null && l.remisLe().isBefore(avant)) {
                String[] pr = cle.split(":");
                res.add(new RunRef(Long.parseLong(pr[0]), Long.parseLong(pr[1])));
            }
        }
        res.sort(java.util.Comparator.comparingLong(RunRef::runId));
        return res;
    }

    /** Lancement courant RUNNING portant cet identifiant, avec la clé de son run ; sous le verrou de la production. */
    private boolean surLancementCourant(String lancementId, java.util.function.Function<String, Boolean> action) {
        String cle = lancementId == null ? null : parLancement.get(lancementId);
        if (cle == null) {
            return false;
        }
        long productionId = Long.parseLong(cle.substring(0, cle.indexOf(':')));
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Lancement l = lancements.get(cle);
            EtatRun r = run(productionId, Long.parseLong(cle.substring(cle.indexOf(':') + 1))).orElse(null);
            if (l == null || !l.lancementId().equals(lancementId) || r == null || r.statut() != RunStatus.RUNNING) {
                return false;
            }
            return action.apply(cle);
        } finally {
            v.unlock();
        }
    }

    @Override
    public boolean marquerRecu(long agentId, String lancementId, Instant maintenant) {
        return surLancementCourant(lancementId, cle -> {
            Lancement l = lancements.get(cle);
            if (l.agentId() != agentId || l.recuLe() != null) {
                return false;
            }
            lancements.put(cle, new Lancement(l.lancementId(), l.agentId(), l.remisLe(), maintenant));
            return true;
        });
    }

    @Override
    public boolean marquerRenvoi(String lancementId, Instant avant, Instant maintenant) {
        return surLancementCourant(lancementId, cle -> {
            Lancement l = lancements.get(cle);
            if (l.recuLe() != null || !l.remisLe().isBefore(avant)) {
                return false;
            }
            lancements.put(cle, new Lancement(l.lancementId(), l.agentId(), maintenant, null));
            return true;
        });
    }

    @Override
    public boolean demarrageAgent(String lancementId, Instant debut, String sortie) {
        return surLancementCourant(lancementId, cle -> {
            String[] pr = cle.split(":");
            long productionId = Long.parseLong(pr[0]);
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId.get(Long.parseLong(pr[1]));
            parId.put(r.id(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), r.statut(), r.tentative(),
                    debut, r.fin(), r.instance(), r.code(), r.motif(), r.sauteParOperateur(), r.details()));
            if (sortie != null) {
                sorties.put(cle, sortie);
            }
            return true;
        });
    }
}
