package com.homelab.app.tempsreel;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.execution.memoire.MagasinMemoireShards;
import com.homelab.app.scheduler.ClockService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Un curseur de flux par shard : chaque événement est diffusé une seule fois. */
class RelaisFluxShardsTest {

    @Test
    void relaisTempsReelLitLesDeuxFlux() {
        MagasinMemoire s0 = new MagasinMemoire();
        MagasinMemoire s1 = new MagasinMemoire();
        TempsReelProperties proprietes = new TempsReelProperties();
        proprietes.setFluxLot(500);
        List<EvenementTempsReel> diffuses = new ArrayList<>();
        RelaisFlux relais = new RelaisFlux(MagasinMemoireShards.creer(s0, s1), chaine -> "ENV" + chaine, diffuses::add,
                () -> true, proprietes, new TempsReelMetrics(new SimpleMeterRegistry()),
                new ClockService(Clock.fixed(Instant.parse("2026-11-23T10:00:00Z"), ZoneOffset.UTC),
                        new com.homelab.app.scheduler.SchedulerProperties()));
        relais.cycle(); // curseurs posés sur la fin de chaque flux

        s0.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD"));
        s1.injecterEvenement(new Evenement("x", 8, 10, RunStatus.DONE_OK, 43, "PROD"));
        relais.cycle();
        relais.cycle();

        assertThat(diffuses).extracting(EvenementTempsReel::runId).containsExactlyInAnyOrder(9L, 10L);

        s1.injecterEvenement(new Evenement("x", 8, 11, RunStatus.RUNNING, 43, "PROD"));
        relais.cycle();
        assertThat(diffuses).extracting(EvenementTempsReel::runId).containsExactlyInAnyOrder(9L, 10L, 11L);
    }
}
