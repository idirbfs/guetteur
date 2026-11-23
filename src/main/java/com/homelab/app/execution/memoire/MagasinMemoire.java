package com.homelab.app.execution.memoire;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ProductionArchivable;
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
    private volatile boolean nonAcquitte;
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
                c.containsKey("motif") ? vide(c.get("motif")) : r.motif(), r.sauteParOperateur(), r.details());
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
    public List<Long> enFile(JobType type) {
        synchronized (pret) {
            return files.getOrDefault(type, new java.util.TreeSet<>()).stream().map(Entree::runId).toList();
        }
    }

    @Override
    public List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance) {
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
    public ResultatDemarrage demarrer(long productionId, long runId, String jeton, Instant maintenant) {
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
            long[] rang = rangs.get(cle);
            long retard = rang == null ? 0 : Math.max(0, maintenant.toEpochMilli() - rang[1]);
            parId.put(runId, new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(), RunStatus.RUNNING,
                    r.tentative() + 1, maintenant, r.fin(), jeton.substring(0, jeton.lastIndexOf(':')), r.code(), r.motif(),
                    r.sauteParOperateur(), r.details()));
            champsRun.computeIfAbsent(cle, k -> new ConcurrentHashMap<>()).put("retardMs", String.valueOf(retard));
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
}
