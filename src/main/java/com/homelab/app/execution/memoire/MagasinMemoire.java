package com.homelab.app.execution.memoire;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ResultatTransition;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Magasin en mémoire (tests) : un verrou par production donne les mêmes garanties d'atomicité qu'un script Redis. */
public class MagasinMemoire implements MagasinExecutions {

    private final Map<Long, EtatProduction> productions = new ConcurrentHashMap<>();
    private final Map<Long, Map<Long, EtatRun>> runs = new ConcurrentHashMap<>();
    private final Set<String> uniques = ConcurrentHashMap.newKeySet();
    private final Map<Long, ReentrantLock> verrous = new ConcurrentHashMap<>();
    private final List<Evenement> flux = new ArrayList<>();

    private ReentrantLock verrou(long productionId) {
        return verrous.computeIfAbsent(productionId, id -> new ReentrantLock());
    }

    @Override
    public boolean creerProduction(EtatProduction p, List<EtatRun> liste) {
        if (!uniques.add(p.chaineId() + ":" + p.date() + ":" + p.occurrence())) {
            return false;
        }
        ReentrantLock v = verrou(p.id());
        v.lock();
        try {
            Map<Long, EtatRun> parId = new ConcurrentHashMap<>();
            liste.forEach(r -> parId.put(r.id(), new EtatRun(r.id(), r.productionId(), r.etapeId(), r.jobId(), r.type(),
                    r.statut(), r.tentative(), r.debut(), r.fin(), vide(r.instance()), r.code(), vide(r.motif()))));
            runs.put(p.id(), parId);
            productions.put(p.id(), p);
        } finally {
            v.unlock();
        }
        return true;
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
            synchronized (flux) {
                flux.add(new Evenement((flux.size() + 1) + "-0", productionId, runId, cible));
            }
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
                c.containsKey("motif") ? vide(c.get("motif")) : r.motif());
    }

    private static String vide(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    @Override
    public List<Evenement> evenements(String apres, int n) {
        long depuis = Long.parseLong(apres.split("-")[0]);
        synchronized (flux) {
            return flux.stream().filter(e -> Long.parseLong(e.id().split("-")[0]) > depuis).limit(n).toList();
        }
    }
}
