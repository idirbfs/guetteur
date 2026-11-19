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
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Données de test de la rétention : une chaîne, un job, puis des productions datées (par JDBC, pour maîtriser les dates). */
class RetentionFixtures {

    private static final AtomicInteger SEQ = new AtomicInteger();

    final JdbcTemplate jdbc;
    final ProductionRepository productions;
    final RunRepository runs;
    final Chain chain;
    final Job job;
    private int jour = 0;

    RetentionFixtures(ApplicationRepository apps, ChainRepository chains, JobRepository jobs, ProductionRepository productions,
                      RunRepository runs, JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.productions = productions;
        this.runs = runs;
        String code = "RET-" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = apps.save(app);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("chaine-" + code);
        this.chain = chains.save(c);
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chains, app));
        j.setName("job-" + code);
        j.setType(JobType.SHELL);
        j.setTaskPayload("echo ok");
        this.job = jobs.save(j);
    }

    /** Une production de statut donné, terminée il y a {@code joursFin} jours, avec {@code nbRuns} runs ayant une sortie. */
    Production production(ProductionStatus statut, int joursFin, int nbRuns) {
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2001, 1, 1).plusDays(jour++));
        p.setStatus(statut);
        p = productions.save(p);
        Timestamp fin = Timestamp.from(Instant.now().minus(joursFin, ChronoUnit.DAYS));
        jdbc.update("UPDATE production SET started_at = ?, ended_at = ? WHERE id = ?", fin, statut == ProductionStatus.RUNNING
                || statut == ProductionStatus.PENDING ? null : fin, p.getId());
        for (int i = 0; i < nbRuns; i++) {
            run(p, RunStatus.DONE_OK, joursFin, "sortie " + i);
        }
        return p;
    }

    Run run(Production p, RunStatus statut, int joursFin, String sortie) {
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(1);
        r = runs.save(r);
        jdbc.update("UPDATE run SET ended_at = ?, output_ref = ? WHERE id = ?",
                Timestamp.from(Instant.now().minus(joursFin, ChronoUnit.DAYS)), sortie, r.getId());
        return r;
    }

    long compter(String table, String ou, Object... args) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + ou, Long.class, args);
    }
}
