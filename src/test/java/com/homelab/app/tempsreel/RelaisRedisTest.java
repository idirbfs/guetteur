package com.homelab.app.tempsreel;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Relais temps réel par Redis Pub/Sub (#152), logique seule : deux répliques sur un canal en mémoire. */
class RelaisRedisTest {

    private static final Instant TS = Instant.parse("2026-11-21T15:00:00Z");

    private static EvenementTempsReel run(long id) {
        return new EvenementTempsReel(EvenementTempsReel.Type.RUN_UPDATED, 12L, 34L, id, "DONE_OK", TS, null, "PROD");
    }

    private static TempsReelMetrics metrics() {
        return new TempsReelMetrics(new SimpleMeterRegistry());
    }

    @Test
    void uneRepliqueRecoitLesIndicesDeLAutreMaisPasLesSiens() {
        CanalMemoire canal = new CanalMemoire();
        List<EvenementTempsReel> chezA = new CopyOnWriteArrayList<>(), chezB = new CopyOnWriteArrayList<>();
        RelaisRedis a = new RelaisRedis(canal, "replique-a", chezA::add, metrics());
        RelaisRedis b = new RelaisRedis(canal, "replique-b", chezB::add, metrics());
        a.demarrer();
        b.demarrer();

        assertThat(a.publier(List.of(run(1), run(2)))).isTrue();

        assertThat(chezB).containsExactly(run(1), run(2));
        assertThat(chezA).as("ses propres indices sont déjà diffusés localement").isEmpty();
    }

    @Test
    void tousLesChampsDeLIndiceSontConserves() {
        CanalMemoire canal = new CanalMemoire();
        List<EvenementTempsReel> recus = new CopyOnWriteArrayList<>();
        RelaisRedis a = new RelaisRedis(canal, "a", e -> { }, metrics());
        RelaisRedis b = new RelaisRedis(canal, "b", recus::add, metrics());
        a.demarrer();
        b.demarrer();
        EvenementTempsReel agent = new EvenementTempsReel(EvenementTempsReel.Type.AGENT_UPDATED, null, null, null, "EN_LIGNE",
                TS.plusMillis(123), 7L, null);
        EvenementTempsReel chaine = new EvenementTempsReel(EvenementTempsReel.Type.CHAIN_UPDATED, 5L, null, null, null, TS, null, "DEV");

        a.publier(List.of(agent, chaine));

        assertThat(recus).containsExactly(agent, chaine);
    }

    @Test
    void unCanalDeconnecteRefuseLaPublicationPourLeRepliSurLOutbox() {
        CanalMemoire canal = new CanalMemoire();
        RelaisRedis a = new RelaisRedis(canal, "a", e -> { }, metrics());
        a.demarrer();
        canal.connecte = false;

        assertThat(a.publier(List.of(run(1)))).isFalse();
        assertThat(canal.publies).isEmpty();
    }

    @Test
    void uneListeVideNePublieRien() {
        CanalMemoire canal = new CanalMemoire();
        RelaisRedis a = new RelaisRedis(canal, "a", e -> { }, metrics());
        assertThat(a.publier(List.of())).isTrue();
        assertThat(canal.publies).isEmpty();
    }

    @Test
    void unMessageIllisibleOuUnTypeInconnuEstIgnoreSansErreur() {
        CanalMemoire canal = new CanalMemoire();
        List<EvenementTempsReel> recus = new CopyOnWriteArrayList<>();
        RelaisRedis b = new RelaisRedis(canal, "b", recus::add, metrics());
        b.demarrer();

        canal.publier("pas du json");
        canal.publier("{\"o\":\"a\",\"e\":[{\"t\":\"TYPE_FUTUR\",\"ts\":\"2026-11-21T15:00:00Z\"},"
                + "{\"t\":\"RUN_UPDATED\",\"c\":1,\"p\":2,\"r\":3,\"s\":\"RUNNING\",\"ts\":\"2026-11-21T15:00:00Z\"}]}");

        assertThat(recus).as("le type inconnu est sauté, le suivant est livré")
                .containsExactly(new EvenementTempsReel(EvenementTempsReel.Type.RUN_UPDATED, 1L, 2L, 3L, "RUNNING", TS, null, null));
    }

    /** Canal Pub/Sub en mémoire : chaque message publié est remis à tous les abonnés, l'émetteur compris (comme Redis). */
    static final class CanalMemoire implements CanalRepliques {
        final List<java.util.function.Consumer<String>> abonnes = new CopyOnWriteArrayList<>();
        final List<String> publies = new CopyOnWriteArrayList<>();
        volatile boolean connecte = true;

        @Override
        public boolean publier(String message) {
            if (!connecte) {
                return false;
            }
            publies.add(message);
            abonnes.forEach(a -> a.accept(message));
            return true;
        }

        @Override
        public void abonner(java.util.function.Consumer<String> recepteur) {
            abonnes.add(recepteur);
        }

        @Override
        public boolean connecte() {
            return connecte;
        }

        @Override
        public void fermer() {
            abonnes.clear();
        }
    }
}
