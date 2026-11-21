package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fin de run en une seule requête (#147) : le CAS terminal pose aussi le code de retour, la sortie et les détails, sans
 * relecture du run ni sauvegarde de l'entité complète. Sur PostgreSQL : les paramètres nuls de {@code coalesce} doivent
 * être acceptés (type déduit de la colonne).
 */
class FinDeRunLegerePostgresTest extends AbstractPostgresTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    private int cas(Long id, RunStatus de, RunStatus vers, Instant debut, Instant fin, Integer code, String sortie, String details) {
        return tx.execute(st -> runRepository.cas(id, de, vers, debut, fin, code, sortie, details));
    }

    @Test
    void leCasDeFinPoseLeResultatEnUneRequete() {
        Run r = runRunning("ok");
        int n = cas(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK, Instant.now(), Instant.now(), 0, "sortie", "détails");
        assertThat(n).isEqualTo(1);
        Run lu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu.getExitCode()).isZero();
        assertThat(lu.getOutputRef()).isEqualTo("sortie");
        assertThat(lu.getDetails()).isEqualTo("détails");
        assertThat(lu.getEndedAt()).isNotNull();
        assertThat(lu.getFinEnregistreeLe()).as("filigrane des cumuls posé comme par le CAS habituel").isNotNull();
    }

    @Test
    void uneSortieOuDesDetailsNulsGardentLaValeurExistante() {
        Run r = runRunning("garde");
        tx.executeWithoutResult(st -> runRepository.updateOutputRefIfRunning(r.getId(), "ref-existante"));
        int n = cas(r.getId(), RunStatus.RUNNING, RunStatus.DONE_KO, null, Instant.now(), null, null, null);
        assertThat(n).isEqualTo(1);
        Run lu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu.getOutputRef()).isEqualTo("ref-existante");
        assertThat(lu.getExitCode()).isNull();
    }

    @Test
    void unCasPerduNeChangeRien() {
        Run r = runRunning("perdu");
        assertThat(cas(r.getId(), RunStatus.PENDING, RunStatus.DONE_OK, null, Instant.now(), 0, "x", "y")).isZero();
        Run lu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu.getDetails()).isNull();
    }

    @Test
    void markTerminalPoseLeResultatPourUnSuccesEtUnEchec() {
        for (RunStatus fin : new RunStatus[]{RunStatus.DONE_OK, RunStatus.DONE_KO}) {
            Run r = runRunning("mt-" + fin);
            runState.markTerminal(r, fin, fin == RunStatus.DONE_OK ? 0 : 3, "ref-" + fin, "fini " + fin);
            Run lu = runRepository.findById(r.getId()).orElseThrow();
            assertThat(lu.getStatus()).isEqualTo(fin);
            assertThat(lu.getExitCode()).isEqualTo(fin == RunStatus.DONE_OK ? 0 : 3);
            assertThat(lu.getOutputRef()).isEqualTo("ref-" + fin);
            assertThat(lu.getDetails()).isEqualTo("fini " + fin);
            assertThat(lu.getEndedAt()).isNotNull();
            assertThat(lu.getStartedAt()).isNotNull();
        }
    }

    // ---- fabrique ----

    private Run runRunning(String nom) {
        String code = "FDR-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Environment env = new Environment();
        env.setCode(code.length() > 32 ? code.substring(0, 32) : code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        Job j = new Job();
        j.setChainId(chain.getId());
        j.setName(nom + "-" + SEQ.incrementAndGet());
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobRepository.save(j);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(j);
        r.setStatus(RunStatus.RUNNING);
        r.setStartedAt(Instant.now());
        r.setAttempt(1);
        return runRepository.save(r);
    }
}
