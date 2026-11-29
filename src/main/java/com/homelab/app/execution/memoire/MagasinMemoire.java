package com.homelab.app.execution.memoire;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.execution.ProductionLue;
import com.homelab.app.execution.ActionProduction;
import com.homelab.app.execution.ActionRun;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.execution.ResultatAction;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatReservation;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.MagasinAgents.Lancement;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatTransition;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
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
    /** Références de sortie par "production:run". */
    private final Map<String, String> sorties = new ConcurrentHashMap<>();
    /** Échéances de suivi des runs (membre -> instant ms) ; distinctes des retries. */
    private final Map<String, Long> echeancesSuivi = new java.util.LinkedHashMap<>();
    /** Battements : instance -> instant d'expiration (ms). */
    private final Map<String, Long> battements = new ConcurrentHashMap<>();
    /** Verrous courts : nom -> (détenteur, expiration ms). */
    private final Map<String, Object[]> verrousCourts = new HashMap<>();
    /** Index des dépendantes : "chaîne source:date" -> productions qui attendent une production de cette chaîne à cette date. */
    private final Map<String, Set<Long>> dependantes = new ConcurrentHashMap<>();
    /** Attendants d'une fille de sous-chaîne, et filles closes qui ont encore des attendants (filet de conclusion). */
    private final Map<Long, Set<com.homelab.app.execution.Attendant>> attendantsParFille = new ConcurrentHashMap<>();
    private final Set<Long> filesAConclure = ConcurrentHashMap.newKeySet();
    private volatile boolean nonAcquitte;
    /** Runs « forcés OK » par un opérateur ("production:run"), conservés par la reprise. */
    private final Set<String> forces = ConcurrentHashMap.newKeySet();
    /** Génération par production : +1 au rechargement depuis l'archive et à la réouverture d'une production close. */
    private final Map<Long, Integer> epochs = new ConcurrentHashMap<>();
    /** Toutes les productions du magasin par chaîne (actives ou terminées non archivées). */
    private final Map<Long, Set<Long>> toutes = new ConcurrentHashMap<>();
    /** Expiration (ms) des clés d'unicité et de dernière occurrence après la purge d'une production archivée. */
    private final Map<String, Long> expirations = new ConcurrentHashMap<>();
    /** Champs supplémentaires bruts : par production, et par "production:run". */
    private final Map<Long, Map<String, String>> champsProduction = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> champsRun = new ConcurrentHashMap<>();
    /** Flux d'archive : demandes, livraisons et accusés. */
    private final List<DemandeEnFlux> archive = new ArrayList<>();
    private long sequenceArchive;

    /** Demande d'archivage : {@code livreeLe} = 0 tant qu'aucun consommateur ne l'a lue. */
    private static final class DemandeEnFlux {
        final String id;
        final long productionId;
        long livreeLe;

        DemandeEnFlux(String id, long productionId) {
            this.id = id;
            this.productionId = productionId;
        }
    }
    /** Ressources (lot 8) : verrou pris APRÈS le verrou de production ; jetons "production:run" -> ressource -> {quantité, acquis ms, ttl ms}. */
    private final Object ressources = new Object();
    private final Map<Long, Integer> utilisees = new java.util.HashMap<>();
    private final Map<String, Map<Long, long[]>> jetonsRessources = new java.util.HashMap<>();
    /** Runs qui ont (eu) des ressources : un retry repasse par la réservation. */
    private final Set<String> avecRessources = new java.util.HashSet<>();
    /** Attentes par ressource (rang de file, puis ancienneté), retries à réserver et ressources dont des jetons ont été rendus. */
    private final Map<Long, java.util.TreeSet<Entree>> attentes = new java.util.HashMap<>();
    private final List<RefRun> aReserver = new ArrayList<>();
    private final Set<Long> liberees = new java.util.LinkedHashSet<>();
    /** Runs PENDING en attente d'une ressource : "production:run" -> id de la ressource bloquante (0 = à réserver). */
    private final Map<String, Long> attentesRessource = new java.util.HashMap<>();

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
        String cleUnique = p.chaineId() + ":" + p.date() + ":" + p.occurrence();
        expirer(cleUnique);
        expirer("d:" + p.chaineId() + ":" + p.date());
        Long existant = uniques.putIfAbsent(cleUnique, p.id());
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
            Integer avant = dernieres.get(p.chaineId() + ":" + p.date());
            dernieres.merge(p.chaineId() + ":" + p.date(), p.occurrence(), Math::max);
            if (avant == null || avant < p.occurrence()) {
                expirations.remove("d:" + p.chaineId() + ":" + p.date()); // SET Redis : lève l'expiration
            }
            toutes.computeIfAbsent(p.chaineId(), c -> ConcurrentHashMap.newKeySet()).add(p.id());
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
        expirer("d:" + chaineId + ":" + date);
        Integer d = dernieres.get(chaineId + ":" + date);
        return d == null ? OptionalInt.empty() : OptionalInt.of(d);
    }

    @Override
    public OptionalLong idProduction(long chaineId, LocalDate date, int occurrence) {
        expirer(chaineId + ":" + date + ":" + occurrence);
        Long id = uniques.get(chaineId + ":" + date + ":" + occurrence);
        return id == null ? OptionalLong.empty() : OptionalLong.of(id);
    }

    @Override
    public long nombreProductionsActives(long chaineId) {
        return actives.getOrDefault(chaineId, Set.of()).size();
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
            if (champs.containsKey("retardMs")) {
                champsRun.computeIfAbsent(productionId + ":" + runId, k -> new ConcurrentHashMap<>())
                        .put("retardMs", champs.get("retardMs"));
            }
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
    public List<Long> reinscrireAbsentes(java.util.Collection<Long> productionIds, Instant a) {
        List<Long> faits = new ArrayList<>();
        Set<Long> vivantes = actives.values().stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toSet());
        for (Long id : productionIds) {
            if (vivantes.contains(id) && aEvaluer.putIfAbsent(id, a.toEpochMilli()) == null) {
                faits.add(id);
            }
        }
        return faits;
    }

    @Override
    public List<Long> retirerFantomes(java.util.Collection<Long> productionIds) {
        List<Long> retirees = new ArrayList<>();
        for (Long id : productionIds) {
            boolean indexee = aEvaluer.containsKey(id) || actives.values().stream().anyMatch(s -> s.contains(id));
            if (indexee && !productions.containsKey(id)) {
                aEvaluer.remove(id);
                actives.values().forEach(s -> s.remove(id));
                retirees.add(id);
            }
        }
        return retirees;
    }

    /** Pour les tests seulement : perd la production (le hash Redis) en laissant ses index actifs. */
    public void oublierProductionPourTest(long productionId) {
        productions.remove(productionId);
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
                    ? p.avecStatut(ProductionStatus.RUNNING)
                    : p);
            long[] rang = rangs.get(cle);
            long retard = rang == null ? 0 : Math.max(0, maintenant.toEpochMilli() - rang[1]);
            champsRun.computeIfAbsent(cle, k -> new ConcurrentHashMap<>()).put("retardMs", String.valueOf(retard));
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
            synchronized (echeancesSuivi) { // comme terminer.lua : l'échéance de suivi de la tentative qui se termine est retirée
                echeancesSuivi.remove(com.homelab.app.execution.Echeance.timeout(productionId, runId, r.tentative()));
            }
            libererRessources(productionId, runId);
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
            libererRessources(productionId, runId);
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
                    synchronized (ressources) {
                        if (avecRessources.contains(cle)) {
                            // un run à ressources les réserve de nouveau avant d'entrer en file (le moteur s'en charge)
                            attentesRessource.put(cle, 0L);
                            aReserver.add(new RefRun(e.productionId(), e.runId()));
                            parId.put(e.runId(), appliquer(r, RunStatus.PENDING,
                                    Map.of("motif", "en attente de la réservation des ressources")));
                            continue;
                        }
                    }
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
            productions.put(productionId, p.avecStatut(cible));
            Set<Long> actives = this.actives.get(p.chaineId());
            if (actives != null) {
                actives.remove(productionId);
            }
            aEvaluer.remove(productionId);
            demanderArchivage(productionId);
            // les productions qui attendent une production de cette chaîne pour cette date sont à réévaluer
            Set<Long> attendent = dependantes.remove(cleDependantes(p.chaineId(), p.date()));
            if (attendent != null) {
                attendent.forEach(id -> aEvaluer.put(id, 0L));
            }
            if (!attendantsParFille.getOrDefault(productionId, Set.of()).isEmpty()) {
                filesAConclure.add(productionId);
            }
            return true;
        } finally {
            v.unlock();
        }
    }

    @Override
    public boolean attendreFille(long filleId, com.homelab.app.execution.Attendant attendant) {
        ReentrantLock v = verrou(filleId);
        v.lock();
        try {
            attendantsParFille.computeIfAbsent(filleId, k -> ConcurrentHashMap.newKeySet()).add(attendant);
            EtatProduction f = productions.get(filleId);
            // fille absente (purgée après archivage) = close, comme dans le script Lua
            boolean close = f == null || (f.statut() != ProductionStatus.PENDING && f.statut() != ProductionStatus.RUNNING);
            if (close) {
                filesAConclure.add(filleId);
            }
            return close;
        } finally {
            v.unlock();
        }
    }

    @Override
    public List<com.homelab.app.execution.Attendant> attendants(long filleId) {
        return List.copyOf(attendantsParFille.getOrDefault(filleId, Set.of()));
    }

    @Override
    public void retirerAttendant(long filleId, com.homelab.app.execution.Attendant attendant) {
        ReentrantLock v = verrou(filleId);
        v.lock();
        try {
            Set<com.homelab.app.execution.Attendant> a = attendantsParFille.get(filleId);
            if (a != null) {
                a.remove(attendant);
            }
            if (a == null || a.isEmpty()) {
                filesAConclure.remove(filleId);
            }
        } finally {
            v.unlock();
        }
    }

    @Override
    public List<Long> fillesAConclure(int n) {
        return filesAConclure.stream().sorted().limit(n).toList();
    }

    @Override
    public boolean reouvrirProduction(long productionId, Instant maintenant) {
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            EtatProduction p = productions.get(productionId);
            if (p == null || (p.statut() != ProductionStatus.DONE_KO && p.statut() != ProductionStatus.ABORTED)) {
                return false;
            }
            Map<Long, EtatRun> parId = runs.getOrDefault(productionId, Map.of());
            for (EtatRun r : List.copyOf(parId.values())) {
                if ((r.statut() == RunStatus.DONE_KO || r.statut() == RunStatus.ABORTED || r.statut() == RunStatus.SKIPPED)
                        && !r.sauteParOperateur()) {
                    parId.put(r.id(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.WAITING,
                            0, r.debut(), null, r.instance(), null, r.motif(), false, null));
                }
            }
            erreurs.remove(productionId);
            productions.put(productionId, p.avecStatut(ProductionStatus.RUNNING));
            actives.computeIfAbsent(p.chaineId(), c -> ConcurrentHashMap.newKeySet()).add(productionId);
            aEvaluer.put(productionId, 0L);
            return true;
        } finally {
            v.unlock();
        }
    }

    private static void verifierCloture(ProductionStatus cible) {
        if (cible != ProductionStatus.DONE_OK && cible != ProductionStatus.DONE_KO && cible != ProductionStatus.SKIPPED) {
            throw new IllegalArgumentException("Statut de clôture attendu (DONE_OK, DONE_KO ou SKIPPED) : " + cible);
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
            return archive.stream().map(d -> d.productionId).toList();
        }
    }

    private static String cleDependantes(long chaineId, LocalDate date) {
        return chaineId + ":" + date;
    }

    @Override
    public void inscrireDependante(long productionId, long chaineSourceId, LocalDate date) {
        dependantes.computeIfAbsent(cleDependantes(chaineSourceId, date), k -> ConcurrentHashMap.newKeySet()).add(productionId);
    }

    @Override
    public void retirerDependante(long productionId, long chaineSourceId, LocalDate date) {
        dependantes.computeIfPresent(cleDependantes(chaineSourceId, date), (k, v) -> {
            v.remove(productionId);
            return v.isEmpty() ? null : v;
        });
    }

    @Override
    public Set<Long> dependantes(long chaineSourceId, LocalDate date) {
        return Set.copyOf(dependantes.getOrDefault(cleDependantes(chaineSourceId, date), Set.of()));
    }

    @Override
    public Optional<String> sortie(long productionId, long runId) {
        return Optional.ofNullable(sorties.get(productionId + ":" + runId));
    }

    /** Pour les tests seulement : vide le magasin (productions, runs, files, champs, événements). */
    public void vider() {
        synchronized (pret) {
            productions.clear();
            runs.clear();
            uniques.clear();
            dernieres.clear();
            actives.clear();
            aEvaluer.clear();
            files.clear();
            jetons.clear();
            rangs.clear();
            champsRun.clear();
            champsProduction.clear();
            k8sEnCours.set(0);
        }
        synchronized (flux) {
            flux.clear();
        }
    }

    /**
     * Pour les tests seulement : pose le statut et des champs de la production que {@link EtatProduction} ne porte pas
     * ({@code debut}, {@code fin}, {@code enErreur}, {@code messageErreur}, {@code parentRun}…), comme le feront les fins (lot 5).
     */
    public void poserProduction(long productionId, ProductionStatus statut, Map<String, String> champs) {
        productions.computeIfPresent(productionId, (id, p) -> statut == null ? p : new EtatProduction(p.id(), p.chaineId(),
                p.date(), p.occurrence(), statut, p.versionChaine(), p.prevueLe()));
        champsProduction.computeIfAbsent(productionId, k -> new ConcurrentHashMap<>()).putAll(champs);
    }

    /** Pour les tests seulement : pose des champs de run hors {@link EtatRun} ({@code force}, {@code agent}, {@code retardMs}…). */
    public void poserRun(long productionId, long runId, Map<String, String> champs) {
        champsRun.computeIfAbsent(productionId + ":" + runId, k -> new ConcurrentHashMap<>()).putAll(champs);
    }

    @Override
    public Optional<ProductionLue> lireProduction(long productionId) {
        EtatProduction p = productions.get(productionId);
        return p == null ? Optional.empty() : Optional.of(lue(p));
    }

    @Override
    public List<ProductionLue> lireProductions(Set<Long> chaines) {
        List<ProductionLue> lues = new ArrayList<>();
        for (EtatProduction p : productions.values()) {
            if (!chaines.isEmpty() && !chaines.contains(p.chaineId())) {
                continue;
            }
            lues.add(lue(p));
        }
        lues.sort(java.util.Comparator.comparingLong(ProductionLue::id));
        return lues;
    }

    private ProductionLue lue(EtatProduction p) {
        {
            Map<String, String> champs = new java.util.LinkedHashMap<>();
            champs.put("chaine", String.valueOf(p.chaineId()));
            champs.put("date", p.date().toString());
            champs.put("occurrence", String.valueOf(p.occurrence()));
            champs.put("statut", p.statut().name());
            champs.put("prevueLe", p.prevueLe() == null ? "" : p.prevueLe().toString());
            champs.put("versionChaine", String.valueOf(p.versionChaine()));
            champs.putAll(champsProduction.getOrDefault(p.id(), Map.of()));
            List<ProductionLue.RunLu> lus = new ArrayList<>();
            for (EtatRun r : runs(p.id())) {
                Map<String, String> c = new java.util.LinkedHashMap<>();
                c.put("etape", String.valueOf(r.etapeId()));
                c.put("job", String.valueOf(r.jobId()));
                c.put("type", r.type().name());
                c.put("statut", r.statut().name());
                c.put("tentative", String.valueOf(r.tentative()));
                c.put("debut", r.debut() == null ? "" : r.debut().toString());
                c.put("fin", r.fin() == null ? "" : r.fin().toString());
                c.put("instance", r.instance() == null ? "" : r.instance());
                c.put("code", r.code() == null ? "" : String.valueOf(r.code()));
                c.put("motif", r.motif() == null ? "" : r.motif());
                c.put("saute", r.sauteParOperateur() ? "1" : "0");
                c.put("details", r.details() == null ? "" : r.details());
                c.putAll(champsRun.getOrDefault(p.id() + ":" + r.id(), Map.of()));
                lus.add(new ProductionLue.RunLu(r.id(), c));
            }
            return new ProductionLue(p.id(), champs, lus);
        }
    }

    @Override
    public int k8sEnCours() {
        return k8sEnCours.get();
    }

    /** Tests : ajoute un événement au flux (l'identifiant est attribué par le magasin ; celui du paramètre est ignoré). */
    public void injecterEvenement(Evenement e) {
        synchronized (flux) {
            flux.add(new Evenement((flux.size() + 1) + "-0", e.productionId(), e.runId(), e.statut(), e.chaineId(),
                    e.environnement()));
        }
    }

    @Override
    public String finDuFlux() {
        synchronized (flux) {
            return flux.isEmpty() ? "0-0" : flux.get(flux.size() - 1).id();
        }
    }

    @Override
    public void programmerEcheances(Map<String, Instant> echeances) {
        synchronized (echeancesSuivi) {
            echeances.forEach((membre, a) -> echeancesSuivi.put(membre, a.toEpochMilli()));
        }
    }

    @Override
    public List<String> retirerEcheancesDues(Instant maintenant, int n) {
        synchronized (echeancesSuivi) {
            List<String> dues = echeancesSuivi.entrySet().stream()
                    .filter(e -> e.getValue() <= maintenant.toEpochMilli())
                    .sorted(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                    .limit(n).map(Map.Entry::getKey).toList();
            dues.forEach(echeancesSuivi::remove);
            return dues;
        }
    }

    @Override
    public List<String> echeancesProgrammees() {
        synchronized (echeancesSuivi) {
            return echeancesSuivi.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                    .map(Map.Entry::getKey).toList();
        }
    }

    @Override
    public void battreInstance(String instance, int ttlS, Instant maintenant) {
        battements.put(instance, maintenant.toEpochMilli() + ttlS * 1000L);
    }

    @Override
    public boolean instanceVivante(String instance, Instant maintenant) {
        Long fin = battements.get(instance);
        return fin != null && fin > maintenant.toEpochMilli();
    }

    @Override
    public java.util.Map<JobType, Long> enFile() {
        java.util.Map<JobType, Long> res = new java.util.EnumMap<>(JobType.class);
        synchronized (pret) {
            files.forEach((t, f) -> res.put(t, (long) f.size()));
        }
        return res;
    }

    @Override
    public long enCoursTotal() {
        return runs.values().stream().flatMap(m -> m.values().stream()).filter(r -> r.statut() == RunStatus.RUNNING).count();
    }

    @Override
    public long productionsActives() {
        return actives.values().stream().mapToLong(Set::size).sum();
    }

    /** Parcours par rang dans l'ordre des identifiants ; le curseur est le nombre d'identifiants déjà rendus. */
    @Override
    public com.homelab.app.execution.PageProductions productionsActives(String curseur, int n) {
        List<Long> tous = actives.values().stream().flatMap(Set::stream).distinct().sorted().toList();
        int debut = Math.min(tous.size(), Integer.parseInt(curseur));
        int fin = Math.min(tous.size(), debut + Math.max(1, n));
        return new com.homelab.app.execution.PageProductions(new ArrayList<>(tous.subList(debut, fin)),
                fin >= tous.size() ? "0" : String.valueOf(fin));
    }

    /** L'index se déduit de l'état des runs : toujours exact, aucun membre périmé. */
    @Override
    public List<String> instancesAvecRunsEnCours() {
        return runs.values().stream().flatMap(m -> m.values().stream())
                .filter(r -> r.statut() == RunStatus.RUNNING && r.instance() != null && !r.instance().isEmpty())
                .map(EtatRun::instance).distinct().toList();
    }

    @Override
    public List<RefRun> runsEnCours(String instance) {
        return runs.values().stream().flatMap(m -> m.values().stream())
                .filter(r -> r.statut() == RunStatus.RUNNING && instance.equals(r.instance()))
                .map(r -> new RefRun(r.productionId(), r.id())).toList();
    }

    @Override
    public void retirerDeLIndex(String instance, RefRun ref) {
        // rien : l'index est calculé
    }

    @Override
    public boolean prendreVerrou(String nom, String detenteur, long ttlMs) {
        synchronized (verrousCourts) {
            Object[] v = verrousCourts.get(nom);
            long maintenant = System.currentTimeMillis();
            if (v == null || (long) v[1] <= maintenant || v[0].equals(detenteur)) {
                verrousCourts.put(nom, new Object[]{detenteur, maintenant + ttlMs});
                return true;
            }
            return false;
        }
    }

    @Override
    public void rendreVerrou(String nom, String detenteur) {
        synchronized (verrousCourts) {
            Object[] v = verrousCourts.get(nom);
            if (v != null && v[0].equals(detenteur)) {
                verrousCourts.remove(nom);
            }
        }
    }

    @Override
    public List<Evenement> evenements(String apres, int n) {
        long depuis = Long.parseLong(apres.split("-")[0]);
        synchronized (flux) {
            return flux.stream().filter(e -> Long.parseLong(e.id().split("-")[0]) > depuis).limit(n).toList();
        }
    }

    @Override
    public ResultatReservation reserverRessources(long productionId, long runId, List<BesoinRessource> besoins, Instant maintenant) {
        String cle = productionId + ":" + runId;
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            if (r == null) {
                return ResultatReservation.NON_ELIGIBLE;
            }
            synchronized (ressources) {
                if (jetonsRessources.containsKey(cle)) {
                    return ResultatReservation.RESERVEE;
                }
                if (r.statut() != RunStatus.WAITING && !(r.statut() == RunStatus.PENDING && attentesRessource.containsKey(cle))) {
                    return ResultatReservation.NON_ELIGIBLE;
                }
                for (BesoinRessource b : besoins) {
                    int utilise = utilisees.getOrDefault(b.ressourceId(), 0);
                    if (utilise + b.quantite() > b.capacite()) {
                        return new ResultatReservation(ResultatReservation.Etat.REFUSEE, b.ressourceId(), utilise, b.capacite());
                    }
                }
                Map<Long, long[]> pris = new java.util.LinkedHashMap<>();
                for (BesoinRessource b : besoins) {
                    utilisees.merge(b.ressourceId(), b.quantite(), Integer::sum);
                    pris.put(b.ressourceId(), new long[]{b.quantite(), maintenant.toEpochMilli(), b.ttlSecondes() * 1000});
                }
                jetonsRessources.put(cle, pris);
                avecRessources.add(cle);
                return ResultatReservation.RESERVEE;
            }
        } finally {
            v.unlock();
        }
    }

    @Override
    public int libererRessources(long productionId, long runId) {
        synchronized (ressources) {
            return rendre(productionId + ":" + runId);
        }
    }

    /** Rend les jetons du run ; l'appelant tient le verrou {@link #ressources}. */
    private int rendre(String cle) {
        Map<Long, long[]> pris = jetonsRessources.remove(cle);
        if (pris == null) {
            return 0;
        }
        pris.forEach((id, jeton) -> {
            utilisees.merge(id, -(int) jeton[0], Integer::sum);
            liberees.add(id);
        });
        return pris.size();
    }

    @Override
    public int ressourceUtilisee(long ressourceId) {
        synchronized (ressources) {
            return utilisees.getOrDefault(ressourceId, 0);
        }
    }

    @Override
    public boolean mettreEnAttente(long productionId, long runId, long ressourceId, Long score, String motif) {
        String cle = productionId + ":" + runId;
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            Map<Long, EtatRun> parId = runs.get(productionId);
            EtatRun r = parId == null ? null : parId.get(runId);
            synchronized (ressources) {
                boolean enAttente = attentesRessource.containsKey(cle);
                if (r == null || (r.statut() != RunStatus.WAITING && !(r.statut() == RunStatus.PENDING && enAttente))) {
                    return false;
                }
                long rang = score != null ? score : rangs.containsKey(cle) ? rangs.get(cle)[0] : 0L;
                rangs.merge(cle, new long[]{rang, 0}, (a, b) -> new long[]{b[0], a[1]});
                retirerDesAttentes(cle);
                attentesRessource.put(cle, ressourceId);
                attentes.computeIfAbsent(ressourceId, k -> new java.util.TreeSet<>()).add(new Entree(rang, ordre++, productionId, runId));
                parId.put(runId, appliquer(r, RunStatus.PENDING, Map.of("motif", motif == null ? "" : motif)));
                if (r.statut() == RunStatus.WAITING) {
                    publier(productionId, runId, RunStatus.PENDING);
                }
                return true;
            }
        } finally {
            v.unlock();
        }
    }

    /** Retire le run de l'attente d'une ressource et de la file des retries à réserver ; l'appelant tient {@link #ressources}. */
    private void retirerDesAttentes(String cle) {
        Long ancienne = attentesRessource.remove(cle);
        if (ancienne != null) {
            String[] pr = cle.split(":");
            attentes.getOrDefault(ancienne, new java.util.TreeSet<>())
                    .removeIf(e -> e.productionId() == Long.parseLong(pr[0]) && e.runId() == Long.parseLong(pr[1]));
            aReserver.removeIf(x -> x.productionId() == Long.parseLong(pr[0]) && x.runId() == Long.parseLong(pr[1]));
        }
    }

    @Override
    public boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant) {
        String cle = productionId + ":" + runId;
        synchronized (pret) {
            ReentrantLock v = verrou(productionId);
            v.lock();
            try {
                Map<Long, EtatRun> parId = runs.get(productionId);
                EtatRun r = parId == null ? null : parId.get(runId);
                synchronized (ressources) {
                    boolean enAttente = attentesRessource.containsKey(cle);
                    if (r == null || !jetonsRessources.containsKey(cle)
                            || (r.statut() != RunStatus.WAITING && !(r.statut() == RunStatus.PENDING && enAttente))) {
                        return false;
                    }
                    long rang = score != null ? score : rangs.containsKey(cle) ? rangs.get(cle)[0] : 0L;
                    retirerDesAttentes(cle);
                    parId.put(runId, appliquer(r, RunStatus.PENDING, Map.of("motif", "")));
                    files.computeIfAbsent(r.type(), t -> new java.util.TreeSet<>()).add(new Entree(rang, ordre++, productionId, runId));
                    rangs.put(cle, new long[]{rang, maintenant.toEpochMilli()});
                    if (r.statut() == RunStatus.WAITING) {
                        publier(productionId, runId, RunStatus.PENDING);
                    }
                    return true;
                }
            } finally {
                v.unlock();
            }
        }
    }

    @Override
    public List<RefRun> enAttente(long ressourceId, int n) {
        synchronized (ressources) {
            return attentes.getOrDefault(ressourceId, new java.util.TreeSet<>()).stream().limit(Math.max(0, n))
                    .map(e -> new RefRun(e.productionId(), e.runId())).toList();
        }
    }

    @Override
    public void retirerAttente(long ressourceId, RefRun run) {
        synchronized (ressources) {
            attentes.getOrDefault(ressourceId, new java.util.TreeSet<>())
                    .removeIf(e -> e.productionId() == run.productionId() && e.runId() == run.runId());
            String cle = run.productionId() + ":" + run.runId();
            if (Long.valueOf(ressourceId).equals(attentesRessource.get(cle))) {
                attentesRessource.remove(cle);
            }
        }
    }

    @Override
    public List<RefRun> aReserver(int n) {
        synchronized (ressources) {
            List<RefRun> res = new ArrayList<>(aReserver.subList(0, Math.min(Math.max(0, n), aReserver.size())));
            aReserver.removeAll(res);
            return res;
        }
    }

    @Override
    public List<Long> ressourcesLiberees(int n) {
        synchronized (ressources) {
            List<Long> res = liberees.stream().limit(Math.max(0, n)).toList();
            res.forEach(liberees::remove);
            return res;
        }
    }

    @Override
    public int balayerRessources(Instant maintenant) {
        List<String> cles;
        synchronized (ressources) {
            cles = new ArrayList<>(jetonsRessources.keySet());
        }
        int rendus = 0;
        for (String cle : cles) {
            String[] pr = cle.split(":");
            long productionId = Long.parseLong(pr[0]);
            long runId = Long.parseLong(pr[1]);
            synchronized (pret) {
                ReentrantLock v = verrou(productionId);
                v.lock();
                try {
                    synchronized (ressources) {
                        rendus += balayerUnRun(cle, productionId, runId, maintenant.toEpochMilli());
                    }
                } finally {
                    v.unlock();
                }
            }
        }
        return rendus;
    }

    /** Voir {@link #balayerRessources} ; l'appelant tient {@link #pret}, le verrou de production et {@link #ressources}. */
    private int balayerUnRun(String cle, long productionId, long runId, long maintenant) {
        Map<Long, long[]> pris = jetonsRessources.get(cle);
        if (pris == null) {
            return 0;
        }
        Map<Long, EtatRun> parId = runs.get(productionId);
        EtatRun r = parId == null ? null : parId.get(runId);
        boolean perime = pris.values().stream().anyMatch(j -> maintenant - j[1] > j[2]);
        boolean rendre;
        boolean relancer = false;
        if (r == null) {
            rendre = true;
        } else {
            switch (r.statut()) {
                case DONE_OK, DONE_KO, SKIPPED, ABORTED -> rendre = true;
                case PENDING -> {
                    boolean enRetry = retries.stream().anyMatch(e -> e.productionId() == productionId && e.runId() == runId);
                    relancer = !enRetry && perime && !instantsDePrise.containsKey(cle);
                    rendre = enRetry || relancer;
                }
                case WAITING -> rendre = perime;
                default -> rendre = false;
            }
        }
        if (!rendre) {
            return 0;
        }
        rendre(cle);
        if (relancer) {
            files.getOrDefault(r.type(), new java.util.TreeSet<>()).removeIf(e -> e.productionId() == productionId && e.runId() == runId);
            retirerDesAttentes(cle);
            attentesRessource.put(cle, 0L);
            aReserver.add(new RefRun(productionId, runId));
            parId.put(runId, appliquer(r, RunStatus.PENDING, Map.of("motif", "en attente de la réservation des ressources")));
        }
        return 1;
    }

    @Override
    public void reinscrireAReserver(RefRun run) {
        synchronized (ressources) {
            aReserver.add(run);
        }
    }

    @Override
    public void signalerRessource(long ressourceId) {
        synchronized (ressources) {
            liberees.add(ressourceId);
        }
    }

    // ---- archive (lot 9) -----------------------------------------------------------------------------------------

    /** Supprime une clé d'unicité ou de dernière occurrence dont la garde est échue ("d:" = dernière occurrence). */
    private void expirer(String cle) {
        Long limite = expirations.get(cle);
        if (limite != null && limite <= System.currentTimeMillis()) {
            expirations.remove(cle);
            if (cle.startsWith("d:")) {
                dernieres.remove(cle.substring(2));
            } else {
                uniques.remove(cle);
            }
        }
    }

    /** Tests : champs supplémentaires bruts d'une production et de ses runs (ce que le script de clôture écrira). */
    public void poserChampsDeTest(long productionId, Map<String, String> production, Map<Long, Map<String, String>> parRun) {
        champsProduction.computeIfAbsent(productionId, k -> new ConcurrentHashMap<>()).putAll(production);
        parRun.forEach((id, c) -> champsRun.computeIfAbsent(productionId + ":" + id, k -> new ConcurrentHashMap<>()).putAll(c));
    }

    /** Tests : change le statut d'une production (la clôture et la reprise n'existent pas encore dans le magasin). */
    public void changerStatutDeTest(long productionId, ProductionStatus statut) {
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            EtatProduction p = productions.get(productionId);
            if (p != null) {
                productions.put(productionId, new EtatProduction(p.id(), p.chaineId(), p.date(), p.occurrence(), statut,
                        p.versionChaine(), p.prevueLe()));
            }
        } finally {
            v.unlock();
        }
    }

    @Override
    public void demanderArchivage(long productionId) {
        synchronized (archive) {
            archive.add(new DemandeEnFlux((++sequenceArchive) + "-0", productionId));
        }
    }

    @Override
    public List<DemandeArchivage> aArchiver(String consommateur, int n, long reclamerApresMs) {
        long maintenant = System.currentTimeMillis();
        List<DemandeArchivage> res = new ArrayList<>();
        synchronized (archive) {
            for (DemandeEnFlux d : archive) {
                if (res.size() >= n) {
                    break;
                }
                if (d.livreeLe == 0 || maintenant - d.livreeLe > reclamerApresMs) {
                    d.livreeLe = maintenant;
                    res.add(new DemandeArchivage(d.id, d.productionId));
                }
            }
        }
        return res;
    }

    @Override
    public Optional<ProductionArchivable> lireArchivable(long productionId) {
        EtatProduction p = productions.get(productionId);
        if (p == null) {
            return Optional.empty();
        }
        List<ProductionArchivable.RunArchivable> liste = runs(productionId).stream()
                .map(r -> new ProductionArchivable.RunArchivable(r,
                        Map.copyOf(champsRun.getOrDefault(productionId + ":" + r.id(), Map.of())))).toList();
        return Optional.of(new ProductionArchivable(p, Map.copyOf(champsProduction.getOrDefault(productionId, Map.of())), liste));
    }

    @Override
    public boolean purger(long productionId, long gardeUniciteS) {
        ReentrantLock v = verrou(productionId);
        v.lock();
        try {
            EtatProduction p = productions.get(productionId);
            if (p == null || !ProductionStatus.TERMINAUX.contains(p.statut())) {
                return false;
            }
            retirer(p, gardeUniciteS);
            return true;
        } finally {
            v.unlock();
        }
    }

    /** Retire la production et ses runs ; unique et dernière occurrence expirent après la garde (0 = tout de suite). */
    private void retirer(EtatProduction p, long gardeUniciteS) {
        long limite = System.currentTimeMillis() + gardeUniciteS * 1000;
        Map<Long, EtatRun> parId = runs.remove(p.id());
        if (parId != null) {
            parId.keySet().forEach(r -> champsRun.remove(p.id() + ":" + r));
        }
        productions.remove(p.id());
        champsProduction.remove(p.id());
        aEvaluer.remove(p.id());
        Set<Long> a = actives.get(p.chaineId());
        if (a != null) {
            a.remove(p.id());
        }
        Set<Long> t = toutes.get(p.chaineId());
        if (t != null) {
            t.remove(p.id());
        }
        String cleUnique = p.chaineId() + ":" + p.date() + ":" + p.occurrence();
        String cleDerniere = p.chaineId() + ":" + p.date();
        boolean derniere = Integer.valueOf(p.occurrence()).equals(dernieres.get(cleDerniere));
        if (gardeUniciteS <= 0) {
            uniques.remove(cleUnique);
            expirations.remove(cleUnique);
            if (derniere) {
                dernieres.remove(cleDerniere);
                expirations.remove("d:" + cleDerniere);
            }
        } else {
            expirations.put(cleUnique, limite);
            if (derniere) {
                expirations.put("d:" + cleDerniere, limite);
            }
        }
    }

    @Override
    public void acquitterArchivage(String entreeId) {
        synchronized (archive) {
            archive.removeIf(d -> d.id.equals(entreeId));
        }
    }

    @Override
    public long archivesEnAttente() {
        synchronized (archive) {
            return archive.size();
        }
    }

    @Override
    public List<EtatProduction> productionsDeLaChaine(long chaineId) {
        return toutes.getOrDefault(chaineId, Set.of()).stream().map(productions::get).filter(java.util.Objects::nonNull)
                .sorted(java.util.Comparator.comparingLong(EtatProduction::id)).toList();
    }

    @Override
    public int supprimerProductionsDeLaChaine(long chaineId) {
        int nbRuns = 0;
        for (EtatProduction p : productionsDeLaChaine(chaineId)) {
            ReentrantLock v = verrou(p.id());
            v.lock();
            try {
                nbRuns += runs.getOrDefault(p.id(), Map.of()).size();
                retirer(p, 0);
            } finally {
                v.unlock();
            }
        }
        toutes.remove(chaineId);
        actives.remove(chaineId);
        return nbRuns;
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
            demanderArchivage(productionId);
        }
    }

    @Override
    public ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace,
                                     Instant maintenant, RunStatus attendu) {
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
                if (attendu != null && attendu != avant) {
                    return ResultatAction.refus(ResultatAction.Code.STATUT_REFUSE, avant, ps);
                }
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
                        demanderArchivage(productionId);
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
    public List<RefRun> pretsPourAgent(long agentId, int n) {
        synchronized (pret) {
            ventiler();
            java.util.TreeSet<Entree> file = filesAgent.get(agentId);
            List<RefRun> res = new ArrayList<>();
            if (file == null) {
                return res;
            }
            for (Entree e : new ArrayList<>(file)) {
                if (!pretPourAgent(e, agentId)) {
                    file.remove(e);
                } else if (res.size() < n) {
                    res.add(new RefRun(e.productionId(), e.runId()));
                }
            }
            return res;
        }
    }

    @Override
    public List<RefRun> remettreAgentLot(long agentId, int runsMax, List<Remise> demandes, Instant maintenant) {
        List<RefRun> pris = new ArrayList<>();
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
                    pris.add(new RefRun(d.productionId(), d.runId()));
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
    public Optional<RefRun> runDuLancement(String lancementId) {
        String cle = lancementId == null ? null : parLancement.get(lancementId);
        if (cle == null) {
            return Optional.empty();
        }
        String[] pr = cle.split(":");
        return Optional.of(new RefRun(Long.parseLong(pr[0]), Long.parseLong(pr[1])));
    }

    @Override
    public List<RefRun> remisSansRecu(long agentId, Instant avant) {
        List<RefRun> res = new ArrayList<>();
        enCoursDeLAgent(agentId);
        for (String cle : new ArrayList<>(enCoursAgents.getOrDefault(agentId, Set.of()))) {
            Lancement l = lancements.get(cle);
            if (l != null && l.recuLe() == null && l.remisLe().isBefore(avant)) {
                String[] pr = cle.split(":");
                res.add(new RefRun(Long.parseLong(pr[0]), Long.parseLong(pr[1])));
            }
        }
        res.sort(java.util.Comparator.comparingLong(RefRun::runId));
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
