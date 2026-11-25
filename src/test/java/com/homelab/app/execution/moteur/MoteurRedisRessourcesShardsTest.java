package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.execution.shard.MagasinShards;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/** Réveil des attentes de ressources par version de libération, sur deux shards réels (bases 15 et 14, VIDÉES). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MoteurRedisRessourcesShardsTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 97_000_000L);

    private static long idSur(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    @Test
    void uneLiberationReveilleLesAttentesDesDeuxShards() {
        String url = System.getProperty("test.redis.url");
        RedisClient c15 = RedisClient.create(url);
        RedisClient c14 = RedisClient.create(url.replaceAll("/\\d+$", "/14"));
        StatefulRedisConnection<String, String> x15 = c15.connect();
        StatefulRedisConnection<String, String> x14 = c14.connect();
        x15.sync().flushdb();
        x14.sync().flushdb();
        MagasinShards m = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(c15, 0, 100), new MagasinRedis(c14, 0, 100)), 0);
        try {
            MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
            SchedulerProperties props = new SchedulerProperties();
            ClockService clock = new ClockService(horloge, props);
            MoteurRedisTest.Source source = new MoteurRedisTest.Source();
            MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
            MoteurRedis moteur = new MoteurRedis(m, source, List.of(exec), mock(MetriquesSla.class),
                    new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
            long ressource = IDS.incrementAndGet();
            BesoinRessource deux = new BesoinRessource(ressource, "quota", 2, 2, 3600);
            BesoinRessource un = new BesoinRessource(ressource, "quota", 1, 2, 3600);

            long[] runs = new long[3];
            long[] prods = new long[3];
            int[] shards = {0, 0, 1}; // détenteur et un attendant sur le shard 0, un attendant sur le shard 1
            for (int i = 0; i < 3; i++) {
                prods[i] = idSur(shards[i]);
                runs[i] = idSur(shards[i]);
                source.ressources.put(runs[i], List.of(i == 0 ? deux : un));
                List<EtatRun> liste = new ArrayList<>();
                liste.add(new EtatRun(runs[i], prods[i], runs[i], runs[i], JobType.SHELL, RunStatus.WAITING, 0, null, null, null,
                        null, null, false, null));
                m.creerProduction(new EtatProduction(prods[i], prods[i], LocalDate.of(2026, 11, 23), 0,
                        ProductionStatus.PENDING, 1, null), liste);
            }
            assertThat(m.reserverRessources(prods[0], runs[0], List.of(deux), clock.now()).reservee()).isTrue();
            for (int i = 1; i < 3; i++) {
                assertThat(m.mettreEnAttente(prods[i], runs[i], ressource, (long) i, "attend")).isTrue();
            }

            moteur.cycleSansEvaluation(); // jetons tous pris : les deux runs restent en attente, chaque shard retient la version lue
            assertThat(exec.lances).isEmpty();
            assertThat(m.pourShard(0).ressourcesEnAttente()).containsExactly(ressource);
            assertThat(m.pourShard(1).ressourcesEnAttente()).containsExactly(ressource);

            m.libererRessources(prods[0], runs[0]);
            moteur.cycleSansEvaluation(); // la version a changé : chaque shard ré-essaie ses attentes

            assertThat(m.enFile(JobType.SHELL).size() + exec.lances.size()).as("les deux runs ont réservé").isEqualTo(2);
            assertThat(m.ressourceUtilisee(ressource)).isEqualTo(2);
            assertThat(m.pourShard(0).ressourcesEnAttente()).isEmpty();
            assertThat(m.pourShard(1).ressourcesEnAttente()).isEmpty();
        } finally {
            m.fermer();
            x15.close();
            x14.close();
            c15.shutdown();
            c14.shutdown();
        }
    }

    /** Une ressource libérée ne réveille que SES attendants ; l'autre ressource n'est pas ré-essayée. */
    @Test
    void seulesLesAttentesDeLaRessourceLibereeSontReessayees() {
        String url = System.getProperty("test.redis.url");
        RedisClient c15 = RedisClient.create(url);
        RedisClient c14 = RedisClient.create(url.replaceAll("/\\d+$", "/14"));
        StatefulRedisConnection<String, String> x15 = c15.connect();
        StatefulRedisConnection<String, String> x14 = c14.connect();
        x15.sync().flushdb();
        x14.sync().flushdb();
        MagasinRedis coordinateur = spy(new MagasinRedis(c15, 0, 100));
        MagasinShards m = new MagasinShards(ROUTEUR, List.of(coordinateur, new MagasinRedis(c14, 0, 100)), 0);
        try {
            MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
            SchedulerProperties props = new SchedulerProperties();
            ClockService clock = new ClockService(horloge, props);
            MoteurRedisTest.Source source = new MoteurRedisTest.Source();
            MoteurRedis moteur = new MoteurRedis(m, source, List.of(new MoteurRedisTest.Executeur(JobType.SHELL)),
                    mock(MetriquesSla.class), new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
            long r1 = IDS.incrementAndGet();
            long r2 = IDS.incrementAndGet();
            BesoinRessource b1 = new BesoinRessource(r1, "r1", 1, 1, 3600);
            BesoinRessource b2 = new BesoinRessource(r2, "r2", 1, 1, 3600);
            long[] prods = new long[4];
            long[] runs = new long[4];
            List<BesoinRessource> besoins = List.of(b1, b2, b1, b2); // détenteurs de r1, r2 puis attendants de r1, r2
            for (int i = 0; i < 4; i++) {
                prods[i] = idSur(i < 2 ? 0 : 1);
                runs[i] = idSur(i < 2 ? 0 : 1);
                source.ressources.put(runs[i], List.of(besoins.get(i)));
                m.creerProduction(new EtatProduction(prods[i], prods[i], LocalDate.of(2026, 11, 23), 0,
                        ProductionStatus.PENDING, 1, null), List.of(new EtatRun(runs[i], prods[i], runs[i], runs[i],
                        JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
            }
            for (int i = 0; i < 2; i++) {
                assertThat(m.reserverRessources(prods[i], runs[i], List.of(besoins.get(i)), clock.now()).reservee()).isTrue();
            }
            for (int i = 2; i < 4; i++) {
                assertThat(m.mettreEnAttente(prods[i], runs[i], besoins.get(i).ressourceId(), (long) i, "attend")).isTrue();
            }
            moteur.cycleSansEvaluation(); // première lecture : tout est essayé une fois
            clearInvocations(coordinateur);

            m.libererRessources(prods[0], runs[0]); // libère r1 seulement
            moteur.cycleSansEvaluation();

            verify(coordinateur).reserverJetons(eq(prods[2]), eq(runs[2]), anyInt(), any(), any());
            verify(coordinateur, never()).reserverJetons(eq(prods[3]), eq(runs[3]), anyInt(), any(), any());
            assertThat(m.ressourceUtilisee(r1)).isEqualTo(1);
            assertThat(m.ressourceUtilisee(r2)).isEqualTo(1);
            assertThat(m.run(prods[2], runs[2]).orElseThrow().statut()).as("réveillé : réservé et lancé").isEqualTo(RunStatus.RUNNING);
            assertThat(m.run(prods[3], runs[3]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        } finally {
            m.fermer();
            x15.close();
            x14.close();
            c15.shutdown();
            c14.shutdown();
        }
    }

    /** Libération entre le refus et l'inscription en attente (version déjà retenue) : le secours périodique ré-essaie le run. */
    @Test
    void uneLiberationPerdueEntreRefusEtInscriptionEstRattrapeParLeSecours() {
        String url = System.getProperty("test.redis.url");
        RedisClient c15 = RedisClient.create(url);
        RedisClient c14 = RedisClient.create(url.replaceAll("/\\d+$", "/14"));
        StatefulRedisConnection<String, String> x15 = c15.connect();
        StatefulRedisConnection<String, String> x14 = c14.connect();
        x15.sync().flushdb();
        x14.sync().flushdb();
        MagasinShards m = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(c15, 0, 100), new MagasinRedis(c14, 0, 100)), 0);
        try {
            MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
            SchedulerProperties props = new SchedulerProperties();
            ClockService clock = new ClockService(horloge, props);
            MoteurRedisTest.Source source = new MoteurRedisTest.Source();
            MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
            MoteurRedis moteur = new MoteurRedis(m, source, List.of(exec), mock(MetriquesSla.class),
                    new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
            long ressource = IDS.incrementAndGet();
            BesoinRessource b = new BesoinRessource(ressource, "mutex", 1, 1, 3600);
            long[] prods = new long[2];
            long[] runs = new long[2];
            for (int i = 0; i < 2; i++) {
                prods[i] = idSur(1);
                runs[i] = idSur(1);
                source.ressources.put(runs[i], List.of(b));
                m.creerProduction(new EtatProduction(prods[i], prods[i], LocalDate.of(2026, 11, 23), 0,
                        ProductionStatus.PENDING, 1, null), List.of(new EtatRun(runs[i], prods[i], runs[i], runs[i],
                        JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
            }
            assertThat(m.reserverRessources(prods[0], runs[0], List.of(b), clock.now()).reservee()).isTrue();
            // le run 1 est refusé (ressource prise) ...
            assertThat(m.reserverRessources(prods[1], runs[1], List.of(b), clock.now()).reservee()).isFalse();
            // ... la libération tombe avant son inscription en attente ; un cycle retient la version
            m.libererRessources(prods[0], runs[0]);
            moteur.cycleSansEvaluation();
            assertThat(m.mettreEnAttente(prods[1], runs[1], ressource, 1L, "attend")).isTrue();

            moteur.cycleSansEvaluation(); // aucune nouvelle libération et le secours n'est pas échu : rien
            assertThat(m.run(prods[1], runs[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
            assertThat(exec.lances).isEmpty();

            horloge.maintenant = horloge.maintenant.plusSeconds(6);
            moteur.cycleSansEvaluation(); // secours : le run attendant est ré-essayé sans autre libération

            assertThat(m.run(prods[1], runs[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
            assertThat(m.ressourceUtilisee(ressource)).isEqualTo(1);
        } finally {
            m.fermer();
            x15.close();
            x14.close();
            c15.shutdown();
            c14.shutdown();
        }
    }
}
