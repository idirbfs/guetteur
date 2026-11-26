package com.homelab.app.scheduler.run;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Succès de runs venus des fils d'exécution (exécuteurs à thread, minuteur des jobs SIMULE), écrits par lots (#159).
 * <p>
 * Avant : une transaction (et une attente du journal de PostgreSQL) par fin de run, soit le tiers des écritures d'un run.
 * Un fil unique prend la première fin déposée, attend au plus {@code scheduler.fins-regroupement-ms} les suivantes
 * (jusqu'à {@code scheduler.demarrage-lot}), puis les écrit en une transaction ({@link RunStateService#terminerLot}, CAS
 * par tentative : le résultat d'une tentative périmée ne conclut jamais la suivante).
 * <p>
 * Sûreté : un lot en échec est rejoué fin par fin (le chemin d'avant) ; à l'arrêt, la file est vidée avant la fermeture
 * du contexte. Seul un arrêt brutal (processus tué) peut perdre les fins encore en file, au plus
 * {@code fins-regroupement-ms} : comme avant pour une fin en cours d'écriture, le run reste RUNNING et la réconciliation
 * des orphelins le conclut. 0 = désactivé (une transaction par fin).
 */
@Component
public class FileDeFins {

    private static final Logger log = LoggerFactory.getLogger(FileDeFins.class);

    private final RunStateService runState;
    private final long regroupementMs;
    private final int lot;
    /** Une file par shard (une seule sans sharding) : un lot ne mêle jamais deux shards, il reste une écriture groupée. */
    private final java.util.List<LinkedBlockingQueue<RunStateService.FinDeRun>> files = new ArrayList<>();
    private final com.homelab.app.execution.shard.ShardRouter routeur;
    private final Thread[] fils;
    private volatile boolean ouvert = true;

    public FileDeFins(RunStateService runState, SchedulerProperties properties) {
        this(runState, properties, (com.homelab.app.execution.shard.ShardRouter) null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FileDeFins(RunStateService runState, SchedulerProperties properties,
                      org.springframework.beans.factory.ObjectProvider<com.homelab.app.execution.shard.ShardRouter> routeur) {
        this(runState, properties, routeur.getIfAvailable());
    }

    /** {@code scheduler.fins-threads} s'applique PAR shard ({@code routeur} nul = un seul shard). */
    public FileDeFins(RunStateService runState, SchedulerProperties properties, com.homelab.app.execution.shard.ShardRouter routeur) {
        this.routeur = routeur != null && routeur.shards() > 1 ? routeur : null;
        this.runState = runState;
        this.regroupementMs = Math.max(0, properties.getFinsRegroupementMs());
        this.lot = Math.max(1, properties.getDemarrageLot());
        if (regroupementMs > 0) {
            // plusieurs fils : un seul fil par réplique écrivait les fins (3 à 4 allers-retours Redis par run, ~200 fins/s) et plafonnait
            // le débit à ~800 fins/s sur 4 répliques
            int n = Math.max(1, properties.getFinsThreads());
            int shards = this.routeur == null ? 1 : this.routeur.shards();
            fils = new Thread[n * shards];
            for (int shard = 0; shard < shards; shard++) {
                LinkedBlockingQueue<RunStateService.FinDeRun> file = new LinkedBlockingQueue<>();
                files.add(file);
                for (int i = 0; i < n; i++) {
                    String nom = this.routeur == null ? "fins-par-lot-" + (i + 1) : "fins-par-lot-" + shard + "-" + (i + 1);
                    fils[shard * n + i] = new Thread(() -> boucle(file), nom);
                    fils[shard * n + i].setDaemon(true);
                    fils[shard * n + i].start();
                }
            }
        } else {
            fils = null;
            files.add(new LinkedBlockingQueue<>());
        }
    }

    /**
     * Dépose un succès à écrire par lot.
     *
     * @return faux si la file est désactivée ou fermée : l'appelant écrit la fin lui-même
     */
    public boolean deposer(RunStateService.FinDeRun fin) {
        if (fils == null || !ouvert) {
            return false;
        }
        files.get(routeur == null ? 0 : routeur.shardDe(fin.run().getId())).add(fin);
        return true;
    }

    private void boucle(LinkedBlockingQueue<RunStateService.FinDeRun> file) {
        while (ouvert || !file.isEmpty()) {
            try {
                RunStateService.FinDeRun premiere = file.poll(200, TimeUnit.MILLISECONDS);
                if (premiere == null) {
                    continue;
                }
                List<RunStateService.FinDeRun> lu = new ArrayList<>();
                lu.add(premiere);
                long limite = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(regroupementMs);
                while (lu.size() < lot) {
                    long reste = limite - System.nanoTime();
                    RunStateService.FinDeRun f = reste > 0 ? file.poll(reste, TimeUnit.NANOSECONDS) : file.poll();
                    if (f == null) {
                        break;
                    }
                    lu.add(f);
                }
                ecrire(lu);
            } catch (InterruptedException e) {
                if (!ouvert) {
                    break;
                }
            } catch (RuntimeException e) {
                log.warn("File des fins de runs : erreur inattendue ({})", e.toString());
            }
        }
    }

    private void ecrire(List<RunStateService.FinDeRun> lu) {
        try {
            runState.terminerLot(lu);
        } catch (RuntimeException e) {
            log.warn("Lot de {} fins de runs non écrit ({}) : écriture fin par fin", lu.size(), e.getClass().getSimpleName());
            for (RunStateService.FinDeRun f : lu) {
                try {
                    if (f.tentative() != null) {
                        runState.markTerminalTentative(f.run(), f.tentative(), com.homelab.app.domain.RunStatus.DONE_OK,
                                f.exitCode(), f.outputRef(), f.details());
                    } else {
                        runState.markTerminal(f.run(), com.homelab.app.domain.RunStatus.DONE_OK, f.exitCode(),
                                f.outputRef(), f.details());
                    }
                } catch (RuntimeException e2) {
                    log.warn("Run {} : fin non écrite ({}), la réconciliation la conclura", f.run().getId(), e2.toString());
                }
            }
        }
    }

    /** Écrit tout ce qui reste (arrêt, tests) ; les dépôts suivants sont écrits par l'appelant. */
    @PreDestroy
    public void fermer() {
        ouvert = false;
        if (fils != null) {
            for (Thread fil : fils) {
                try {
                    fil.join(TimeUnit.SECONDS.toMillis(30));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        List<RunStateService.FinDeRun> reste = new ArrayList<>();
        files.forEach(f -> f.drainTo(reste));
        if (!reste.isEmpty()) {
            ecrire(reste);
        }
    }

    /** Attend que la file soit vide et le lot en cours écrit (tests). */
    void attendreVide(long maxMs) throws InterruptedException {
        long limite = System.currentTimeMillis() + maxMs;
        while (files.stream().anyMatch(f -> !f.isEmpty()) && System.currentTimeMillis() < limite) {
            Thread.sleep(5);
        }
        Thread.sleep(Math.min(maxMs, regroupementMs + 50));
    }
}
