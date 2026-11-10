package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** Métriques Micrometer : clients connectés, événements émis et perdus (par raison). */
class MetriquesTempsReelTest extends AbstractTempsReelTest {

    @Autowired MeterRegistry registre;
    @Autowired ConcentrateurSessions sessions;

    /** Publicateur dont le thread de diffusion n'est pas démarré (aucun accès base : les dépendances sont inertes). */
    private static PublicateurTempsReel publicateurNonDemarre(TempsReelProperties proprietes, TempsReelMetrics metrics) {
        ClockService clock = new ClockService(Clock.systemUTC(), new SchedulerProperties());
        ConcentrateurSessions concentrateur = new ConcentrateurSessions(metrics);
        RelaisOutbox outbox = new RelaisOutbox(null, new org.springframework.jdbc.support.JdbcTransactionManager(),
                proprietes, clock, concentrateur, metrics, "test");
        return new PublicateurTempsReel(proprietes, clock, metrics, concentrateur,
                new ResolveurContexte(null, proprietes), outbox);
    }

    private double perdus(MeterRegistry r, String raison) {
        return r.get("scheduler_realtime_events_lost_total").tag("raison", raison).counter().count();
    }

    @Test
    void laFilePleineDuPublicateurPerdLEvenementSansJamaisBloquerNiLever() {
        SimpleMeterRegistry local = new SimpleMeterRegistry();
        TempsReelMetrics metrics = new TempsReelMetrics(local);
        TempsReelProperties proprietes = new TempsReelProperties();
        proprietes.setPublishQueueSize(2);
        // le thread de diffusion n'est pas démarré : la file se remplit
        PublicateurTempsReel publicateurBloque = publicateurNonDemarre(proprietes, metrics);

        long debut = System.nanoTime();
        assertThatCode(() -> {
            for (int i = 0; i < 5; i++) {
                publicateurBloque.publier(EvenementTempsReel.chaine((long) i, "APP"));
            }
        }).doesNotThrowAnyException();
        assertThat((System.nanoTime() - debut) / 1_000_000).isLessThan(500);

        assertThat(local.get("scheduler_realtime_events_emitted_total").counter().count()).isEqualTo(2);
        assertThat(perdus(local, TempsReelMetrics.FILE)).isEqualTo(3);
    }

    @Test
    void unPublicateurDesactiveNEmetRien() {
        SimpleMeterRegistry local = new SimpleMeterRegistry();
        TempsReelMetrics metrics = new TempsReelMetrics(local);
        TempsReelProperties proprietes = new TempsReelProperties();
        proprietes.setEnabled(false);
        PublicateurTempsReel publicateurInactif = publicateurNonDemarre(proprietes, metrics);
        publicateurInactif.publier(EvenementTempsReel.chaine(1L, "APP"));
        assertThat(local.get("scheduler_realtime_events_emitted_total").counter().count()).isZero();
    }

    @Test
    void lesClientsConnectesEtLesEvenementsEmisSontComptes() throws Exception {
        double clientsAvant = registre.get("scheduler_realtime_clients_connected").gauge().value();
        double emisAvant = registre.get("scheduler_realtime_events_emitted_total").counter().count();
        double envoyeesAvant = registre.get("scheduler_realtime_frames_sent_total").counter().count();
        ClientWs client = connecter();
        try {
            assertThat(registre.get("scheduler_realtime_clients_connected").gauge().value())
                    .isEqualTo(clientsAvant + 1);
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));
            assertThat(client.suivante(5000)).isNotNull();
            assertThat(registre.get("scheduler_realtime_events_emitted_total").counter().count())
                    .isEqualTo(emisAvant + 1);
            assertThat(registre.get("scheduler_realtime_frames_sent_total").counter().count())
                    .isGreaterThanOrEqualTo(envoyeesAvant + 1);
        } finally {
            client.fermer();
        }
        long fin = System.currentTimeMillis() + 5000;
        while (registre.get("scheduler_realtime_clients_connected").gauge().value() > clientsAvant
                && System.currentTimeMillis() < fin) {
            Thread.sleep(20);
        }
        assertThat(registre.get("scheduler_realtime_clients_connected").gauge().value()).isEqualTo(clientsAvant);
    }

    @Test
    void unEvenementSurUnRunSupprimeEstPerduParResolutionSansTuerLeThreadDeDiffusion() throws Exception {
        double avant = perdus(registre, TempsReelMetrics.RESOLUTION);
        ClientWs client = connecter();
        try {
            publicateur.publier(EvenementTempsReel.run(987_654_321L, "DONE_OK"));
            publicateur.publier(EvenementTempsReel.production(987_654_322L, "DONE_OK"));
            long sentinelle = emettreSentinelle();
            assertThat(jusquALaSentinelle(client, sentinelle)).as("rien d'annoncé pour des objets inexistants").isEmpty();
            assertThat(perdus(registre, TempsReelMetrics.RESOLUTION)).isEqualTo(avant + 2);
        } finally {
            client.fermer();
        }
    }

    @Test
    void toutesLesMetriquesSontEnregistreesSansEtiquetteMetier() {
        assertThat(registre.getMeters().stream().map(m -> m.getId().getName()).distinct())
                .contains("scheduler_realtime_clients_connected", "scheduler_realtime_events_emitted_total",
                        "scheduler_realtime_frames_sent_total", "scheduler_realtime_events_lost_total");
        for (String raison : new String[]{"file", "resolution", "client_lent", "envoi", "outbox"}) {
            assertThat(registre.get("scheduler_realtime_events_lost_total").tag("raison", raison).counter()).isNotNull();
        }
        // la seule étiquette est la raison de la perte : jamais de chaîne, d'application ni d'utilisateur
        assertThat(registre.getMeters().stream().filter(m -> m.getId().getName().startsWith("scheduler_realtime_"))
                .flatMap(m -> m.getId().getTags().stream()).map(t -> t.getKey()).distinct()).containsExactly("raison");
    }
}
