package com.homelab.app.creation;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.execution.BlocsIdentifiants;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.moteur.SourceConfiguration;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.SautEtapePrevuRepository;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.creation.RegistreProductionsRedis;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Identifiants porteurs du shard à N = 3 (séquences simulées, magasin en mémoire, aucun cluster Redis). */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class RegistreProductionsRedisShardsTest {

    @Autowired MagasinExecutions magasin;
    @Autowired ProductionRepository productions;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainRepository chaines;
    @Autowired SautEtapePrevuRepository sauts;
    @Autowired PublicateurTempsReel temps;
    @Autowired SchedulerMetrics metrics;
    @Autowired SourceConfiguration source;
    @Autowired EnvironmentRepository environments;
    @Autowired JobRepository jobs;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    private Chain chaine(Environment env, String nom) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName(nom);
        c = chaines.save(c);
        for (String n : new String[] {"a", "b", "c"}) {
            Job job = new Job();
            job.setChainId(c.getId());
            job.setName(n);
            job.setType(JobType.SIMULE);
            job.setTaskPayload("{\"dureeMs\":20}");
            job = jobs.save(job);
            ChainStep e = new ChainStep();
            e.setChain(c);
            e.setJob(job);
            e.setName(n);
            etapes.save(e);
        }
        return c;
    }

    @Test
    void productionEtRunsPortentLeurShardAvecTroisShards() {
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(transactions);
        ShardRouter router = new ShardRouter(3);
        JdbcTemplate faux = Mockito.mock(JdbcTemplate.class);
        AtomicLong bloc = new AtomicLong(0);
        Mockito.when(faux.queryForObject(Mockito.anyString(), Mockito.eq(Long.class)))
                .thenAnswer(x -> bloc.getAndAdd(BlocsIdentifiants.TAILLE_BLOC));
        RegistreProductionsRedis registre = new RegistreProductionsRedis(magasin, new BlocsIdentifiants(faux), productions,
                etapes, chaines, sauts, temps, metrics, source, router);

        Environment env = new Environment();
        env.setCode("REG-SH3");
        env = environments.save(env);
        Set<Integer> shardsVus = new HashSet<>();
        Set<Long> ids = new HashSet<>();
        int n = 0;
        // jusqu'à avoir vu les trois shards (les ids de chaînes sont consécutifs, le routeur les mélange), dans le MÊME registre
        while (shardsVus.size() < 3 && n < 60) {
            Chain c = chaine(env, "chaine-sh-" + n++);
            Production p = tx.execute(st -> registre.creer(c, LocalDate.of(2026, 11, 25), 0, Instant.now(), Instant.now()));
            assertThat(p.getId() % 3).as("production de la chaîne %d", c.getId()).isEqualTo(router.shardDeChaine(c.getId()));
            assertThat(magasin.runs(p.getId())).hasSize(3).allSatisfy(r -> {
                assertThat(r.id() % 3).isEqualTo(router.shardDe(p.getId()));
                assertThat(ids.add(r.id())).as("run unique").isTrue();
            });
            assertThat(ids.add(p.getId())).as("production unique").isTrue();
            shardsVus.add(router.shardDeChaine(c.getId()));
        }
        assertThat(shardsVus).containsExactlyInAnyOrder(0, 1, 2);
    }
}
