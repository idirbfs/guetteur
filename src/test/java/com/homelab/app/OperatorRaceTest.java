package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Course entre une action opérateur et une transition du moteur (CAS en transaction à part) survenue
 * entre la lecture du run et son écriture. Une action qui réécrit l'entité lue (save) écraserait la
 * transition du moteur avec son statut périmé ; elle doit passer par un CAS sur le statut lu et, s'il est
 * perdu, refuser (409) plutôt que d'écraser.
 * <p>
 * Déterminisme (PostgreSQL) : la transaction du test tient le verrou de la ligne du run, l'action
 * opérateur lit le run puis attend ce verrou au moment d'écrire ; le test attend de voir la session
 * bloquée dans {@code pg_stat_activity}, applique alors la transition « du moteur » et commit.
 */
class OperatorRaceTest extends AbstractPostgresTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired OperatorService operatorService;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @Test
    void unMaintienNEcrasePasLeDemarrageDuRunParLeMoteur() throws Exception {
        Run run = run(RunStatus.PENDING);

        Throwable echec = courseAvecTransitionDuMoteur(run,
                "UPDATE run SET status = 'RUNNING', attempt = 1, started_at = now() WHERE id = ? AND status = 'PENDING'",
                () -> operatorService.holdRun(run.getId(), "test"));

        assertThat(echec).as("le maintien d'un run déjà démarré est refusé").isInstanceOf(ConflictException.class);
        Run apres = runRepository.findById(run.getId()).orElseThrow();
        assertThat(apres.getStatus()).as("le run démarré par le moteur ne doit pas passer HELD").isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getAttempt()).as("la tentative posée par le moteur est conservée").isEqualTo(1);
        assertThat(apres.getStartedAt()).isNotNull();
    }

    @Test
    void uneLiberationNEcrasePasUneTransitionDuMoteur() throws Exception {
        Run run = run(RunStatus.HELD);

        Throwable echec = courseAvecTransitionDuMoteur(run,
                "UPDATE run SET status = 'ABORTED', ended_at = now() WHERE id = ? AND status = 'HELD'",
                () -> operatorService.releaseRun(run.getId(), "test"));

        assertThat(echec).isInstanceOf(ConflictException.class);
        assertThat(runRepository.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void unAbortNEcrasePasUnRunTermineEntreTemps() throws Exception {
        Run run = run(RunStatus.RUNNING);

        Throwable echec = courseAvecTransitionDuMoteur(run,
                "UPDATE run SET status = 'DONE_OK', exit_code = 0, ended_at = now() WHERE id = ? AND status = 'RUNNING'",
                () -> operatorService.abortRun(run.getId(), "test"));

        assertThat(echec).as("un run terminé entre-temps ne peut plus être arrêté").isInstanceOf(ConflictException.class);
        Run apres = runRepository.findById(run.getId()).orElseThrow();
        assertThat(apres.getStatus()).as("le succès du moteur ne doit pas être écrasé").isEqualTo(RunStatus.DONE_OK);
        assertThat(apres.getExitCode()).isEqualTo(0);
    }

    @Test
    void unAbortDeProductionLaisseUnRunTermineEntreTempsEnPlace() throws Exception {
        Run run = run(RunStatus.RUNNING);

        Throwable echec = courseAvecTransitionDuMoteur(run,
                "UPDATE run SET status = 'DONE_OK', exit_code = 0, ended_at = now() WHERE id = ? AND status = 'RUNNING'",
                () -> operatorService.abortProduction(run.getProduction().getId(), "test"));

        assertThat(echec).as("l'arrêt de la production aboutit : le run terminé n'a rien à arrêter").isNull();
        Run apres = runRepository.findById(run.getId()).orElseThrow();
        assertThat(apres.getStatus()).as("le succès du moteur ne doit pas être écrasé").isEqualTo(RunStatus.DONE_OK);
        assertThat(apres.getExitCode()).isEqualTo(0);
        assertThat(productionRepository.findById(run.getProduction().getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.ABORTED);
    }

    /**
     * Lance {@code action} dans un autre thread, attend qu'elle soit bloquée sur le verrou de la ligne du
     * run (tenu par la transaction du test), applique {@code transitionSql} (paramètre : l'id du run) puis
     * commit. Renvoie l'exception levée par l'action, ou null si elle a abouti.
     */
    private Throwable courseAvecTransitionDuMoteur(Run run, String transitionSql, Supplier<?> action) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> appel = new TransactionTemplate(transactionManager).execute(tx -> {
                Integer moi = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                jdbc.queryForList("SELECT id FROM run WHERE id = ? FOR UPDATE", run.getId());
                Future<?> lance = pool.submit((Callable<Object>) action::get);
                try {
                    attendreUneSessionBloqueePar(moi, lance);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                assertThat(jdbc.update(transitionSql, run.getId())).as("transition du moteur").isEqualTo(1);
                return lance;
            });
            try {
                appel.get(15, TimeUnit.SECONDS);
                return null;
            } catch (ExecutionException e) {
                return e.getCause();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void attendreUneSessionBloqueePar(Integer pid, Future<?> appel) throws InterruptedException {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < limite) {
            if (appel.isDone()) {
                fail("l'action opérateur s'est terminée sans attendre le verrou du run");
            }
            Integer bloquees = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity"
                    + " WHERE wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))", Integer.class, pid);
            if (bloquees != null && bloquees > 0) {
                return;
            }
            Thread.sleep(20);
        }
        fail("aucune session bloquée sur le verrou du run au bout de 10 s");
    }

    private Run run(RunStatus statut) {
        String code = "RACE-" + SEQUENCE.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);

        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);

        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);

        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setStatus(statut);
        run.setAttempt(0);
        if (statut == RunStatus.RUNNING) {
            run.setStartedAt(Instant.now());
            run.setAttempt(1);
        }
        return runRepository.save(run);
    }
}
