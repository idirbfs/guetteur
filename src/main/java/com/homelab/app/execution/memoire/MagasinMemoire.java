package com.homelab.app.execution.memoire;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.ActionProduction;
import com.homelab.app.execution.ActionRun;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.execution.ResultatAction;
import com.homelab.app.execution.ResultatDemarrage;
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
public class MagasinMemoire implements MagasinExecutions {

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
    /** Runs « forcés OK » par un opérateur ("production:run"), conservés par la reprise. */
    private final Set<String> forces = ConcurrentHashMap.newKeySet();
    /** Génération par production : +1 au rechargement depuis l'archive et à la réouverture d'une production close. */
    private final Map<Long, Integer> epochs = new ConcurrentHashMap<>();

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

    // ---- Actions opérateur (lot 12) ----

    private static boolean close(ProductionStatus s) {
        return ProductionStatus.TERMINAUX.contains(s);
    }

    private static String borner(String s) {
        return s.length() <= EtatRun.DETAILS_MAX ? s : s.substring(s.length() - EtatRun.DETAILS_MAX);
    }

    /** Détails existants suivis de la trace, bornés (fin conservée). */
    private static String ajouter(String existant, String trace) {
        return trace == null || trace.isBlank() ? existant : borner(existant == null ? trace : existant + " | " + trace);
    }

    /** Trace placée en tête des détails existants. */
    private static String devant(String existant, String trace) {
        return trace == null || trace.isBlank() ? existant : borner(existant == null ? trace : trace + " | " + existant);
    }

    private static EtatRun nouveau(EtatRun r, RunStatus statut, int tentative, Instant debut, Instant fin, String instance,
                                   Integer code, boolean saute, String details) {
        return new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), statut, tentative, debut, fin, instance,
                code, r.motif(), saute, details);
    }

    private static EtatProduction avecStatut(EtatProduction p, ProductionStatus statut) {
        return new EtatProduction(p.id(), p.chaineId(), p.date(), p.occurrence(), statut, p.versionChaine(), p.prevueLe());
    }

    /**
     * Sort le run du circuit d'exécution (file de prêts, prise, échéance de retry, correspondance run -> production, place K8S
     * s'il était RUNNING ou pris). Appelé sous le verrou {@code pret} et celui de la production.
     */
    private void sortir(EtatRun r) {
        String cle = r.productionId() + ":" + r.id();
        java.util.TreeSet<Entree> file = files.get(r.type());
        if (file != null) {
            file.removeIf(e -> e.productionId() == r.productionId() && e.runId() == r.id());
        }
        boolean pris = jetons.remove(cle) != null;
        instantsDePrise.remove(cle);
        retries.removeIf(e -> e.productionId() == r.productionId() && e.runId() == r.id());
        runProd.remove(r.id());
        sorties.remove(cle);
        if (r.type() == JobType.K8S_JOB && (r.statut() == RunStatus.RUNNING || pris)) {
            k8sEnCours.updateAndGet(c -> Math.max(0, c - 1));
        }
    }

    /** Remet le run comme neuf (WAITING, compteurs à zéro), sorti du circuit ; les détails sont conservés. */
    private void remettre(Map<Long, EtatRun> parId, EtatRun r, boolean effacerSaut) {
        sortir(r);
        parId.put(r.id(), nouveau(r, RunStatus.WAITING, 0, null, null, null, null,
                !effacerSaut && r.sauteParOperateur(), r.details()));
        publier(r.productionId(), r.id(), RunStatus.WAITING);
    }

    /** Les SKIPPED de propagation (pas les sauts opérateur) repartent en WAITING ; renvoie leur nombre. */
    private int remettreSautes(Map<Long, EtatRun> parId) {
        int n = 0;
        for (EtatRun x : List.copyOf(parId.values())) {
            if (x.statut() == RunStatus.SKIPPED && !x.sauteParOperateur()) {
                remettre(parId, x, false);
                n++;
            }
        }
        return n;
    }

    private void rouvrir(EtatProduction p) {
        productions.put(p.id(), avecStatut(p, ProductionStatus.RUNNING));
        if (close(p.statut())) {
            epochs.merge(p.id(), 1, Integer::sum);
            actives.computeIfAbsent(p.chaineId(), c -> ConcurrentHashMap.newKeySet()).add(p.id());
        }
    }

    /** Production encore active : à réévaluer. Production close et rechargée : elle repart vers l'archive. */
    private void apresAction(long productionId) {
        EtatProduction p = productions.get(productionId);
        if (!close(p.statut())) {
            aEvaluer.put(productionId, 0L);
        } else if (epochs.getOrDefault(productionId, 0) > 0) {
            archive.add(productionId);
        }
    }

    @Override
    public ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace,
                                     Instant maintenant) {
        if (action == ActionRun.DEFINIR && cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO
                && cible != RunStatus.RUNNING && cible != RunStatus.WAITING) {
            throw new IllegalArgumentException("Statut non modifiable : " + cible);
        }
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatProduction p = productions.get(productionId);
                EtatRun r = parId == null ? null : parId.get(runId);
                if (p == null || r == null) {
                    return ResultatAction.absente();
                }
                RunStatus avant = r.statut();
                ProductionStatus ps = p.statut();
                boolean rouvrir = false;
                switch (action) {
                    case MAINTENIR -> {
                        if (avant != RunStatus.WAITING && avant != RunStatus.PENDING) {
                            return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                        }
                        sortir(r);
                        parId.put(runId, nouveau(r, RunStatus.HELD, r.tentative(), r.debut(), r.fin(), r.instance(), r.code(),
                                r.sauteParOperateur(), r.details()));
                        publier(productionId, runId, RunStatus.HELD);
                        return ResultatAction.faite(avant, ps, 1);
                    }
                    case LIBERER -> {
                        if (avant != RunStatus.HELD) {
                            return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                        }
                        remettre(parId, r, false);
                    }
                    case SAUTER -> {
                        if (avant != RunStatus.WAITING && avant != RunStatus.PENDING && avant != RunStatus.HELD) {
                            return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                        }
                        sortir(r);
                        parId.put(runId, nouveau(r, RunStatus.SKIPPED, r.tentative(), r.debut(), maintenant, r.instance(),
                                r.code(), true, ajouter(r.details(), trace)));
                        publier(productionId, runId, RunStatus.SKIPPED);
                    }
                    case ARRETER -> {
                        if (avant != RunStatus.WAITING && avant != RunStatus.PENDING && avant != RunStatus.RUNNING
                                && avant != RunStatus.HELD) {
                            return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                        }
                        sortir(r);
                        parId.put(runId, nouveau(r, RunStatus.ABORTED, r.tentative(), r.debut(), maintenant, r.instance(),
                                r.code(), r.sauteParOperateur(), ajouter(r.details(), trace)));
                        publier(productionId, runId, RunStatus.ABORTED);
                    }
                    case FORCER_OK -> {
                        if (avant != RunStatus.DONE_KO && avant != RunStatus.ABORTED) {
                            return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                        }
                        parId.put(runId, nouveau(r, RunStatus.DONE_OK, r.tentative(), r.debut(),
                                r.fin() == null ? maintenant : r.fin(), r.instance(), r.code(), r.sauteParOperateur(),
                                ajouter(r.details(), trace)));
                        forces.add(productionId + ":" + runId);
                        publier(productionId, runId, RunStatus.DONE_OK);
                        int remis = remettreSautes(parId);
                        rouvrir = ps == ProductionStatus.DONE_KO || ps == ProductionStatus.ABORTED || (close(ps) && remis > 0);
                    }
                    case DEFINIR -> {
                        if (avant == cible) {
                            return ResultatAction.faite(avant, ps, 0);
                        }
                        sortir(r);
                        switch (cible) {
                            case DONE_OK, DONE_KO -> parId.put(runId, nouveau(r, cible, r.tentative(),
                                    r.debut() == null ? maintenant : r.debut(), maintenant, r.instance(),
                                    r.code() == null ? (cible == RunStatus.DONE_OK ? 0 : 1) : r.code(), r.sauteParOperateur(),
                                    devant(r.details(), trace)));
                            case RUNNING -> {
                                parId.put(runId, nouveau(r, RunStatus.RUNNING, r.tentative() + 1, maintenant, null, null,
                                        r.code(), r.sauteParOperateur(), devant(r.details(), trace)));
                                runProd.put(runId, productionId);
                                if (r.type() == JobType.K8S_JOB) {
                                    k8sEnCours.incrementAndGet();
                                }
                            }
                            default -> parId.put(runId, nouveau(r, RunStatus.WAITING, 0, null, null, null, null,
                                    r.sauteParOperateur(), devant(r.details(), trace)));
                        }
                        publier(productionId, runId, cible);
                        if (cible == RunStatus.DONE_OK || cible == RunStatus.WAITING) {
                            remettreSautes(parId);
                        }
                        rouvrir = (cible == RunStatus.RUNNING && (close(ps) || ps == ProductionStatus.PENDING))
                                || (cible == RunStatus.WAITING && close(ps))
                                || (cible == RunStatus.DONE_OK && (ps == ProductionStatus.DONE_KO || ps == ProductionStatus.ABORTED));
                    }
                }
                if (rouvrir) {
                    rouvrir(p);
                }
                apresAction(productionId);
                return ResultatAction.faite(avant, ps, action == ActionRun.DEFINIR && avant == cible ? 0 : 1);
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public ResultatAction agirSurProduction(long productionId, ActionProduction action, String trace, Instant maintenant,
                                            int versionChaine, List<EtatRun> nouveauxRuns) {
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatProduction p = productions.get(productionId);
                if (p == null || parId == null) {
                    return ResultatAction.absente();
                }
                ProductionStatus ps = p.statut();
                int touches = 0;
                switch (action) {
                    case REPRENDRE -> {
                        if (parId.values().stream().anyMatch(r -> r.statut() == RunStatus.RUNNING)) {
                            return ResultatAction.refus(ResultatAction.Code.RUN_EN_COURS, null, ps);
                        }
                        if (ps != ProductionStatus.DONE_KO && ps != ProductionStatus.ABORTED) {
                            return ResultatAction.refus(ResultatAction.Code.PRODUCTION_REFUSEE, null, ps);
                        }
                        long enEchec = parId.values().stream()
                                .filter(r -> r.statut() == RunStatus.DONE_KO || r.statut() == RunStatus.ABORTED).count();
                        if (enEchec == 0 && !erreurs.containsKey(productionId)) {
                            return ResultatAction.refus(ResultatAction.Code.RIEN_A_REPRENDRE, null, ps);
                        }
                        for (EtatRun r : List.copyOf(parId.values())) {
                            if (r.statut() == RunStatus.DONE_KO || r.statut() == RunStatus.ABORTED
                                    || (r.statut() == RunStatus.SKIPPED && !r.sauteParOperateur())) {
                                remettre(parId, r, false);
                                touches++;
                            }
                        }
                        if (erreurs.remove(productionId) != null) {
                            for (EtatRun r : List.copyOf(parId.values())) {
                                if (r.type() == JobType.ERREUR_APPLICATION && r.statut() == RunStatus.DONE_OK) {
                                    remettre(parId, r, false);
                                    touches++;
                                }
                            }
                        }
                        rouvrir(p);
                    }
                    case RELANCER -> {
                        for (EtatRun r : List.copyOf(parId.values())) {
                            remettre(parId, r, true);
                            touches++;
                        }
                        for (EtatRun n : nouveauxRuns) {
                            parId.put(n.id(), n);
                            publier(productionId, n.id(), RunStatus.WAITING);
                            touches++;
                        }
                        EtatProduction relue = productions.get(productionId);
                        boolean etaitFermee = close(ps);
                        productions.put(productionId, new EtatProduction(relue.id(), relue.chaineId(), relue.date(),
                                relue.occurrence(), ProductionStatus.PENDING, versionChaine > 0 ? versionChaine : relue.versionChaine(),
                                relue.prevueLe()));
                        if (etaitFermee) {
                            epochs.merge(productionId, 1, Integer::sum);
                            actives.computeIfAbsent(p.chaineId(), c -> ConcurrentHashMap.newKeySet()).add(productionId);
                        }
                    }
                    case ARRETER -> {
                        if (ps != ProductionStatus.PENDING && ps != ProductionStatus.RUNNING) {
                            return ResultatAction.refus(ResultatAction.Code.PRODUCTION_REFUSEE, null, ps);
                        }
                        for (EtatRun r : List.copyOf(parId.values())) {
                            if (r.statut() == RunStatus.WAITING || r.statut() == RunStatus.PENDING
                                    || r.statut() == RunStatus.RUNNING || r.statut() == RunStatus.HELD) {
                                sortir(r);
                                parId.put(r.id(), nouveau(r, RunStatus.ABORTED, r.tentative(), r.debut(), maintenant,
                                        r.instance(), r.code(), r.sauteParOperateur(), ajouter(r.details(), trace)));
                                publier(productionId, r.id(), RunStatus.ABORTED);
                                touches++;
                            }
                        }
                        productions.put(productionId, avecStatut(p, ProductionStatus.ABORTED));
                        Set<Long> actives = this.actives.get(p.chaineId());
                        if (actives != null) {
                            actives.remove(productionId);
                        }
                        aEvaluer.remove(productionId);
                        archive.add(productionId);
                        return ResultatAction.faite(null, ps, touches);
                    }
                }
                apresAction(productionId);
                return ResultatAction.faite(null, ps, touches);
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public OptionalLong localiserRun(long runId) {
        OptionalLong enCours = productionDuRun(runId);
        if (enCours.isPresent()) {
            return enCours;
        }
        return runs.entrySet().stream().filter(e -> e.getValue().containsKey(runId)).mapToLong(Map.Entry::getKey).findFirst();
    }

    @Override
    public boolean recharger(ProductionArchivee a) {
        EtatProduction p = a.production();
        synchronized (pret) {
            ReentrantLock v = verrou(p.id());
            v.lock();
            try {
                if (productions.containsKey(p.id())) {
                    return false;
                }
                Map<Long, EtatRun> parId = new ConcurrentHashMap<>();
                a.runs().forEach(r -> parId.put(r.id(), r));
                runs.put(p.id(), parId);
                productions.put(p.id(), p);
                uniques.put(p.chaineId() + ":" + p.date() + ":" + p.occurrence(), p.id());
                dernieres.merge(p.chaineId() + ":" + p.date(), p.occurrence(), Math::max);
                epochs.put(p.id(), 1);
                if (a.enErreur()) {
                    erreurs.put(p.id(), a.messageErreur() == null ? "" : a.messageErreur());
                }
                a.forces().forEach(r -> forces.add(p.id() + ":" + r));
                return true;
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public boolean retirerRechargee(long productionId) {
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                EtatProduction p = productions.get(productionId);
                if (p == null || !close(p.statut()) || epochs.getOrDefault(productionId, 0) != 1) {
                    return false;
                }
                productions.remove(productionId);
                runs.remove(productionId);
                uniques.remove(p.chaineId() + ":" + p.date() + ":" + p.occurrence());
                erreurs.remove(productionId);
                epochs.remove(productionId);
                forces.removeIf(c -> c.startsWith(productionId + ":"));
                return true;
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public boolean estForce(long productionId, long runId) {
        return forces.contains(productionId + ":" + runId);
    }

    @Override
    public int epoch(long productionId) {
        return epochs.getOrDefault(productionId, 0);
    }
}
