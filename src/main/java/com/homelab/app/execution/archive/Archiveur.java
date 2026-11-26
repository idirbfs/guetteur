package com.homelab.app.execution.archive;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Archive les productions terminées du magasin dans postgres (mode redis). Tourne sur CHAQUE réplique, sans lease : le
 * groupe de consommateurs du flux {@code app0000:archive} répartit les demandes, et une demande restée sans accusé est reprise
 * par une autre réplique. Par cycle : lecture d'au plus {@code archive-lot} demandes, écriture d'un lot en une transaction
 * (repli : une production à la fois), puis seulement APRÈS le commit purge des clés Redis et accusé. Un crash entre le commit
 * et la purge rejoue la demande : la production existe déjà dans postgres, rien n'est doublé ni recompté.
 * <p>
 * Une demande dont la production n'est plus terminale (reprise par un opérateur avant l'archivage) ou n'existe plus est
 * simplement acquittée : une production n'est jamais à la fois active et archivée.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class Archiveur {

    private static final Logger log = LoggerFactory.getLogger(Archiveur.class);

    private final MagasinExecutions magasin;
    private final EcritureArchive ecriture;
    private final SchedulerProperties proprietes;
    private final String instance;
    private final Counter productionsArchivees;
    private final Counter runsArchives;
    private final Counter echecs;
    /** Lectures, purges et accusés d'un lot en parallèle : chacun est un échange Redis, ~12 par production. */
    private final ExecutorService io;
    private final int fils;

    @Autowired
    public Archiveur(MagasinExecutions magasin, EcritureArchive ecriture, SchedulerProperties proprietes,
                     MeterRegistry registre, LeaseService lease) {
        this(magasin, ecriture, proprietes, registre, lease.instanceId());
    }

    public Archiveur(MagasinExecutions magasin, EcritureArchive ecriture, SchedulerProperties proprietes,
                     MeterRegistry registre, String instance) {
        this.magasin = magasin;
        this.ecriture = ecriture;
        this.proprietes = proprietes;
        this.instance = instance;
        this.fils = Math.max(1, proprietes.getMoteur().getArchiveThreads());
        AtomicInteger numero = new AtomicInteger();
        this.io = Executors.newFixedThreadPool(fils, r -> {
            Thread t = new Thread(r, "archiveur-io-" + numero.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.productionsArchivees = Counter.builder("scheduler_archive_productions_total")
                .description("Productions terminées archivées dans postgres").register(registre);
        this.runsArchives = Counter.builder("scheduler_archive_runs_total")
                .description("Runs archivés dans postgres").register(registre);
        this.echecs = Counter.builder("scheduler_archive_echecs_total")
                .description("Archivages de production en échec (la demande est rejouée)").register(registre);
        Gauge.builder("scheduler_archive_en_attente", this, Archiveur::enAttente)
                .description("Demandes d'archivage encore dans le flux").register(registre);
    }

    private double enAttente() {
        try {
            return magasin.archivesEnAttente();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    /** Nombre de shards du magasin (1 sans répartition) : la boucle de l'archiveur lance un fil par shard. */
    public int nombreDeShards() {
        return Math.max(1, magasin.nombreDeShards());
    }

    /** Un cycle : archive les demandes disponibles. Renvoie le nombre de productions archivées par cet appel. */
    public int cycle() {
        int total = 0;
        for (int shard = 0; shard < Math.max(1, magasin.nombreDeShards()); shard++) {
            try {
                total += cycle(shard);
            } catch (RuntimeException e) {
                // un shard en panne ne prive pas les suivants : ils sont archivés à chaque cycle
                log.error("Archive : cycle du shard {} en échec, les autres shards continuent : {}", shard, e.toString());
            }
        }
        return total;
    }

    /**
     * Un cycle d'UN shard : un consommateur par shard sur le flux d'archive de CE shard (identifiants d'entrée bruts, accusés
     * sur le même shard). Le nom du consommateur est celui de l'instance, suffixé du shard au-delà d'un shard. La lecture de la
     * production et la purge passent par le magasin routé (les identifiants de production portent leur shard).
     */
    public int cycle(int shard) {
        SchedulerProperties.Moteur m = proprietes.getMoteur();
        boolean shardes = magasin.nombreDeShards() > 1;
        MagasinExecutions files = shardes ? magasin.pourShard(shard) : magasin;
        String consommateur = shardes ? instance + "-s" + shard : instance;
        List<DemandeArchivage> demandes = files.aArchiver(consommateur, m.getArchiveLot(), m.getArchiveReclamationS() * 1000L);
        if (demandes.isEmpty()) {
            return 0;
        }
        // une production demandée deux fois (rejeu) n'est écrite qu'une fois ; toutes ses entrées sont acquittées ensemble
        Map<Long, List<DemandeArchivage>> parProduction = new LinkedHashMap<>();
        for (DemandeArchivage d : demandes) {
            parProduction.computeIfAbsent(d.productionId(), k -> new ArrayList<>()).add(d);
        }
        List<ProductionArchivable> aEcrire = new ArrayList<>();
        List<Long> ids = new ArrayList<>(parProduction.keySet());
        List<java.util.Optional<ProductionArchivable>> lues = enParallele(ids, magasin::lireArchivable);
        List<String> aAcquitter = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            Map.Entry<Long, List<DemandeArchivage>> e = Map.entry(ids.get(i), parProduction.get(ids.get(i)));
            var lue = lues.get(i);
            if (lue.isEmpty()) {
                log.debug("Archive : production {} absente du magasin, demande acquittée", e.getKey());
                e.getValue().forEach(d -> aAcquitter.add(d.id()));
            } else if (!ProductionStatus.TERMINAUX.contains(lue.get().production().statut())) {
                log.info("Archive : production {} non terminale ({}), demande acquittée sans archivage", e.getKey(),
                        lue.get().production().statut());
                e.getValue().forEach(d -> aAcquitter.add(d.id()));
            } else {
                aEcrire.add(lue.get());
            }
        }
        if (aEcrire.isEmpty()) {
            acquitter(files, aAcquitter);
            return 0;
        }
        Map<Long, EcritureArchive.Issue> issues = ecrire(aEcrire);
        int archivees = 0;
        List<ProductionArchivable> aPurger = new ArrayList<>();
        List<Long> gardes = new ArrayList<>();
        for (ProductionArchivable a : aEcrire) {
            EcritureArchive.Issue issue = issues.get(a.production().id());
            if (issue == null) {
                continue; // échec : la demande reste sans accusé et sera reprise
            }
            if (issue == EcritureArchive.Issue.ARCHIVEE) {
                archivees++;
                productionsArchivees.increment();
                runsArchives.increment(a.runs().size());
            }
            aPurger.add(a);
            // purge APRÈS le commit ; une chaîne disparue n'a plus de raison de garder l'unicité
            gardes.add(issue == EcritureArchive.Issue.CHAINE_DISPARUE ? 0L : m.getArchiveGardeS());
        }
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < aPurger.size(); i++) {
            indices.add(i);
        }
        enParallele(indices, i -> {
            ProductionArchivable a = aPurger.get(i);
            if (!magasin.purger(a.production().id(), gardes.get(i))) {
                log.warn("Archive : production {} archivée mais non purgée (reprise concurrente ?)", a.production().id());
            }
            return Boolean.TRUE;
        });
        for (ProductionArchivable a : aPurger) {
            parProduction.get(a.production().id()).forEach(d -> aAcquitter.add(d.id()));
        }
        acquitter(files, aAcquitter);
        return archivees;
    }

    /** Un lot en une transaction ; en cas d'échec, une production à la fois (celles qui échouent restent en attente). */
    private Map<Long, EcritureArchive.Issue> ecrire(List<ProductionArchivable> lot) {
        try {
            return ecriture.archiverLot(lot);
        } catch (RuntimeException e) {
            log.warn("Archive : lot de {} production(s) annulé ({}), nouvel essai une par une", lot.size(), e.toString());
        }
        Map<Long, EcritureArchive.Issue> issues = new LinkedHashMap<>();
        for (ProductionArchivable a : lot) {
            try {
                issues.put(a.production().id(), ecriture.archiverUne(a));
            } catch (RuntimeException e) {
                echecs.increment();
                log.error("Archive : production {} en échec, rejouée plus tard : {}", a.production().id(), e.toString());
            }
        }
        return issues;
    }

    /** Accuse toutes les entrées d'un coup (XACK et XDEL sur la liste), après la purge. */
    private void acquitter(MagasinExecutions files, List<String> entreeIds) {
        if (!entreeIds.isEmpty()) {
            files.acquitterArchivages(entreeIds);
        }
    }

    /** Applique {@code f} à chaque élément sur le pool d'E/S (l'ordre du résultat est celui de la liste) ; sans pool utile : en séquence. */
    private <T, R> List<R> enParallele(List<T> elements, Function<T, R> f) {
        List<R> res = new ArrayList<>(elements.size());
        if (fils == 1 || elements.size() < 4) {
            elements.forEach(e -> res.add(f.apply(e)));
            return res;
        }
        List<Future<R>> futurs = new ArrayList<>(elements.size());
        for (T e : elements) {
            futurs.add(io.submit(() -> f.apply(e)));
        }
        for (Future<R> futur : futurs) {
            try {
                res.add(futur.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Archive interrompue", e);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(e.getCause());
            }
        }
        return res;
    }

    @jakarta.annotation.PreDestroy
    void arreter() {
        io.shutdownNow();
    }
}
