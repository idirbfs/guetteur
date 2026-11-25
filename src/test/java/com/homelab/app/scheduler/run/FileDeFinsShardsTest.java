package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Run;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** Une file de fins par shard : un lot ne mêle jamais deux shards. */
class FileDeFinsShardsTest {

    private static RunStateService.FinDeRun fin(long runId) {
        Run run = mock(Run.class);
        org.mockito.Mockito.when(run.getId()).thenReturn(runId);
        return new RunStateService.FinDeRun(run, 0, null, "ok", 0);
    }

    @Test
    void finsGroupeesParShard() throws Exception {
        RunStateService runState = mock(RunStateService.class);
        List<List<Long>> lots = new CopyOnWriteArrayList<>();
        List<String> fils = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            List<RunStateService.FinDeRun> lot = inv.getArgument(0);
            lots.add(lot.stream().map(f -> f.run().getId()).toList());
            fils.add(Thread.currentThread().getName());
            return null;
        }).when(runState).terminerLot(anyList());
        SchedulerProperties props = new SchedulerProperties();
        props.setFinsRegroupementMs(100);
        props.setFinsThreads(1);
        ShardRouter routeur = new ShardRouter(2);
        FileDeFins file = new FileDeFins(runState, props, routeur);
        try {
            List<Long> melange = new ArrayList<>(List.of(10L, 11L, 12L, 13L, 14L, 15L));
            Collections.shuffle(melange);
            melange.forEach(id -> assertThat(file.deposer(fin(id))).isTrue());
            file.attendreVide(2000);
        } finally {
            file.fermer();
        }
        assertThat(lots).isNotEmpty();
        for (int i = 0; i < lots.size(); i++) {
            List<Long> lot = lots.get(i);
            long shard = routeur.shardDe(lot.get(0));
            assertThat(lot).allMatch(id -> routeur.shardDe(id) == shard);
            assertThat(fils.get(i)).startsWith("fins-par-lot-" + shard + "-");
        }
        assertThat(lots.stream().flatMap(List::stream)).containsExactlyInAnyOrder(10L, 11L, 12L, 13L, 14L, 15L);
    }
}
