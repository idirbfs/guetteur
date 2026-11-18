package com.homelab.app.tempsreel;

import com.homelab.app.instance.InstancesServeur;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code INSTANCE_UPDATED} : trame sans donnée, filtre d'accès des agents, diffusion locale au seul changement. */
class InstanceUpdatedTest {

    private final ConcentrateurSessions concentrateur = new ConcentrateurSessions(new TempsReelMetrics(new SimpleMeterRegistry()));
    private final AtomicLong runs = new AtomicLong();
    private final ClockService horloge = new ClockService(Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), ZoneOffset.UTC),
            new SchedulerProperties());

    /** Registre simulé : une instance dont le nombre de runs en cours suit {@link #runs}. */
    private final InstancesServeur instances = new InstancesServeur(null, horloge, new SchedulerProperties()) {
        @Override
        public List<Instance> lister() {
            return List.of(new Instance("app-a-1a2b", "app-a", Instant.EPOCH, Instant.parse("2026-11-18T12:00:00Z"),
                    Etat.ACTIVE, null));
        }

        @Override
        public Map<String, Long> runsEnCours() {
            return Map.of("app-a-1a2b", runs.get());
        }
    };

    @AfterEach
    void arreter() {
        concentrateur.arreter();
    }

    @Test
    void laTrameNePorteQueLeTypeEtLInstant() {
        assertThat(EvenementTempsReel.instances().avecTs(Instant.parse("2026-11-18T12:00:00Z")).versJson())
                .isEqualTo("{\"type\":\"INSTANCE_UPDATED\",\"ts\":\"2026-11-18T12:00:00Z\"}");
    }

    @Test
    void memeFiltreQueLesAgents() {
        EvenementTempsReel e = EvenementTempsReel.instances();
        assertThat(new SessionTempsReel("s", null, Set.of("*"), null, 10, Runnable::run, (s, r) -> { }).accepte(e)).isTrue();
        assertThat(new SessionTempsReel("s", null, Set.of("APP"), null, 10, Runnable::run, (s, r) -> { }).accepte(e)).isFalse();
    }

    @Test
    void diffuseSeulementQuandLesInstancesChangent() throws Exception {
        CanalCapture canal = new CanalCapture();
        concentrateur.enregistrer(new SessionTempsReel("s", canal, Set.of("*"), null, 10, concentrateur.executeurEnvoi(),
                concentrateur::echecSession));
        AnnonceInstances annonce = new AnnonceInstances(instances, concentrateur, horloge, 0);

        annonce.observer(); // première observation : référence, rien n'est diffusé
        annonce.observer(); // inchangé
        Thread.sleep(100);
        assertThat(canal.trames).isEmpty();

        runs.set(12);
        annonce.observer();
        canal.attendre(1);
        assertThat(canal.trames).containsExactly("{\"type\":\"INSTANCE_UPDATED\",\"ts\":\"2026-11-18T12:00:00Z\"}");
    }

    @Test
    void unTypeInconnuDeLOutboxEstIgnoreSansBloquer() {
        assertThat(RelaisOutbox.type("INSTANCE_UPDATED")).isEqualTo(EvenementTempsReel.Type.INSTANCE_UPDATED);
        assertThat(RelaisOutbox.type("TYPE_FUTUR")).isNull();
    }
}
