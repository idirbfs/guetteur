package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.domain.Application;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Corrections de revue : pré-démarrage relu avant lancement, abandon remis PENDING, composantes de liens. */
@SpringBootTest
class CorrectionsRevuePerfTest {

    private static final AtomicInteger N = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired JdbcTemplate jdbc;

    /** Les beans peuvent être proxifiés : la réflexion vise l'objet réel. */
    private static <T> T cible(T bean) {
        return org.springframework.test.util.AopTestUtils.getTargetObject(bean);
    }

    private Run run(String payload, RunStatus statut, int attempt) {
        Application app = new Application();
        app.setCode("REV-" + N.incrementAndGet());
        app.setName(app.getCode());
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload(payload);
        job = jobRepository.save(job);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("c-" + app.getCode());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        s = stepRepository.save(s);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(java.time.LocalDate.of(2043, 1, 1).plusDays(N.get()));
        p.setOccurrence(0);
        p.setStatus(ProductionStatus.RUNNING);
        p = productionRepository.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(attempt);
        return runRepository.save(r);
    }

    private Object appeler(String nom, Class<?> type, Object arg) throws Exception {
        Method m = RunScheduler.class.getDeclaredMethod(nom, type);
        m.setAccessible(true);
        return m.invoke(cible(runScheduler), arg);
    }

    @Test
    void unPreDemarreAbandonneParUnOperateurNeLanceRien() throws Exception {
        Path marque = Files.createTempFile("revue", ".txt");
        Files.delete(marque);
        Run r = run("touch " + marque, RunStatus.ABORTED, 1); // abort opérateur entre le lot et le lancement
        Run lu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(appeler("lancerPreDemarre", Run.class, lu)).isEqualTo(false);
        Thread.sleep(500);
        assertThat(Files.exists(marque)).as("rien n'a été lancé").isFalse();
        assertThat(runRepository.statutDe(r.getId())).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void unPreDemarreNonLanceEstRemisPendingSansPerdreSesRetries() throws Exception {
        Run r = run("true", RunStatus.RUNNING, 1);
        jdbc.update("update run set started_at = current_timestamp where id = ?", r.getId());
        Field f = RunScheduler.class.getDeclaredField("preDemarresPasse");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Long, Run> map = (Map<Long, Run>) f.get(cible(runScheduler));
        map.put(r.getId(), r);
        try {
            appeler0("abandonnerLesPreDemarresRestants");
        } finally {
            map.clear();
        }
        Run apres = runRepository.findById(r.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(apres.getAttempt()).isZero();
        assertThat(apres.getStartedAt()).isNull();
    }

    private void appeler0(String nom) throws Exception {
        Method m = RunScheduler.class.getDeclaredMethod(nom);
        m.setAccessible(true);
        m.invoke(cible(runScheduler));
    }

    @Test
    void lesChainesLieesFormentUneSeuleComposante() throws Exception {
        Run a = run("true", RunStatus.WAITING, 0);
        Run b = run("true", RunStatus.WAITING, 0);
        Run c = run("true", RunStatus.WAITING, 0);
        Long ca = a.getProduction().getChain().getId();
        Long cb = b.getProduction().getChain().getId();
        Long cc = c.getProduction().getChain().getId();
        linkRepository.save(new ChainLink(ca, cc, DependencyCondition.ON_SUCCESS));
        linkRepository.save(new ChainLink(cb, cc, DependencyCondition.ON_SUCCESS));
        Method m = TriggerScheduler.class.getDeclaredMethod("composantesDesLiens");
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Long, Long> racines = (Map<Long, Long>) m.invoke(cible(triggerScheduler));
        assertThat(racines.get(ca)).isEqualTo(racines.get(cb)).isEqualTo(racines.get(cc));
    }
}
