package com.homelab.app.execution.archive;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.execution.memoire.MagasinMemoireShards;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** L'archiveur lit et acquitte le flux d'archive de chaque shard, identifiants bruts, sans croiser les shards. */
class ArchiveurShardsTest {

    private static void terminee(MagasinMemoire shard, long p, long r) {
        Instant t = Instant.parse("2026-11-23T10:00:00Z");
        shard.creerProduction(new EtatProduction(p, 1, LocalDate.of(2026, 11, 23), 0, ProductionStatus.DONE_OK, 1, null),
                List.of(new EtatRun(r, p, 1, 1, JobType.SHELL, RunStatus.DONE_OK, 1, t, t.plusSeconds(1), "pod-a", 0, null,
                        false, null)));
        shard.demanderArchivage(p);
    }

    @Test
    void archivageDesDeuxShards() {
        MagasinMemoire s0 = new MagasinMemoire();
        MagasinMemoire s1 = new MagasinMemoire();
        terminee(s0, 5_002, 5_102); // identifiants pairs : shard 0 (ShardRouter.shardDe)
        terminee(s1, 5_001, 5_101);
        EcritureArchive ecriture = mock(EcritureArchive.class);
        when(ecriture.archiverLot(anyList())).thenAnswer(inv -> {
            Map<Long, EcritureArchive.Issue> issues = new LinkedHashMap<>();
            for (ProductionArchivable a : inv.<List<ProductionArchivable>>getArgument(0)) {
                issues.put(a.production().id(), EcritureArchive.Issue.ARCHIVEE);
            }
            return issues;
        });
        Archiveur archiveur = new Archiveur(MagasinMemoireShards.creer(s0, s1), ecriture, new SchedulerProperties(),
                new SimpleMeterRegistry(), "pod-a");

        assertThat(archiveur.cycle()).isEqualTo(2);

        assertThat(s0.production(5_002)).isEmpty();
        assertThat(s1.production(5_001)).isEmpty();
        assertThat(s0.archivesEnAttente()).isZero();
        assertThat(s1.archivesEnAttente()).isZero();
        assertThat(archiveur.cycle()).isZero();
    }

    @Test
    void unShardEnPanneNePriveJamaisLesSuivants() {
        MagasinMemoire s0 = org.mockito.Mockito.spy(new MagasinMemoire());
        MagasinMemoire s1 = new MagasinMemoire();
        org.mockito.Mockito.doThrow(new IllegalStateException("shard 0 injoignable")).when(s0)
                .aArchiver(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt(),
                        org.mockito.ArgumentMatchers.anyLong());
        terminee(s1, 5_001, 5_101);
        EcritureArchive ecriture = mock(EcritureArchive.class);
        when(ecriture.archiverLot(anyList())).thenAnswer(inv -> {
            Map<Long, EcritureArchive.Issue> issues = new LinkedHashMap<>();
            for (ProductionArchivable a : inv.<List<ProductionArchivable>>getArgument(0)) {
                issues.put(a.production().id(), EcritureArchive.Issue.ARCHIVEE);
            }
            return issues;
        });
        Archiveur archiveur = new Archiveur(MagasinMemoireShards.creer(s0, s1), ecriture, new SchedulerProperties(),
                new SimpleMeterRegistry(), "pod-a");

        assertThat(archiveur.cycle()).isEqualTo(1); // le shard 1 est archivé malgré la panne du shard 0
        assertThat(s1.production(5_001)).isEmpty();
    }
}
