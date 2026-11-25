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
    private final LinkedBlockingQueue<RunStateService.FinDeRun> file = new LinkedBlockingQueue<>();
    private final Thread[] fils;
    private volatile boolean ouvert = true;

    public FileDeFins(RunStateService runState, SchedulerProperties properties) {
        this.runState = runState;
        this.regroupementMs = Math.max(0, properties.getFinsRegroupementMs());
        this.lot = Math.max(1, properties.getDemarrageLot());
        if (regroupementMs > 0) {
            // plusieurs fils : un seul fil par réplique écrivait les fins (3 à 4 allers-retours Redis par run, ~200 fins/s) et plafonnait
            // le débit à ~800 fins/s sur 4 répliques
            int n = Math.max(1, properties.getFinsThreads());
            fils = new Thread[n];
            for (int i = 0; i < n; i++) {
                fils[i] = new Thread(this::boucle, "fins-par-lot-" + (i + 1));
                fils[i].setDaemon(true);
                fils[i].start();
            }
        } else {
            fils = null;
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
        file.add(fin);
        return true;
    }

    private void boucle() {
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
        file.drainTo(reste);
        if (!reste.isEmpty()) {
            ecrire(reste);
        }
    }

    /** Attend que la file soit vide et le lot en cours écrit (tests). */
    void attendreVide(long maxMs) throws InterruptedException {
        long limite = System.currentTimeMillis() + maxMs;
        while (!file.isEmpty() && System.currentTimeMillis() < limite) {
            Thread.sleep(5);
        }
        Thread.sleep(Math.min(maxMs, regroupementMs + 50));
    }
}
