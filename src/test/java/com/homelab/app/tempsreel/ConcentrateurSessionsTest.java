package com.homelab.app.tempsreel;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Diffusion locale : un client lent ou muet est retiré, sans effet sur les autres ni sur celui qui diffuse. */
class ConcentrateurSessionsTest {

    private SimpleMeterRegistry registre;
    private TempsReelMetrics metrics;
    private ConcentrateurSessions concentrateur;

    @BeforeEach
    void preparer() {
        registre = new SimpleMeterRegistry();
        metrics = new TempsReelMetrics(registre);
        concentrateur = new ConcentrateurSessions(metrics);
    }

    @AfterEach
    void arreter() {
        concentrateur.arreter();
    }

    private static class Canal implements SessionTempsReel.Canal {
        final List<WebSocketMessage<?>> recus = new CopyOnWriteArrayList<>();
        final List<CloseStatus> fermetures = new CopyOnWriteArrayList<>();
        final CountDownLatch debloque = new CountDownLatch(1);
        volatile boolean bloquer;

        @Override
        public void envoyer(WebSocketMessage<?> message) throws IOException {
            if (bloquer) {
                try {
                    debloque.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            recus.add(message);
        }

        @Override
        public void fermer(CloseStatus statut) {
            fermetures.add(statut);
        }
    }

    private SessionTempsReel ajouter(String id, Canal canal, int taille, Set<String> acces, Instant echeance) {
        SessionTempsReel s = new SessionTempsReel(id, canal, acces, echeance, taille,
                concentrateur.executeurEnvoi(), concentrateur::echecSession);
        concentrateur.enregistrer(s);
        return s;
    }

    private static void attendre(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long fin = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private double perdus(String raison) {
        return registre.get("scheduler_realtime_events_lost_total").tag("raison", raison).counter().count();
    }

    @Test
    void unClientLentEstDeconnecteLesAutresRecoiventToutEtLaDiffusionNeBloquePas() throws Exception {
        Canal sain = new Canal();
        Canal lent = new Canal();
        lent.bloquer = true;
        ajouter("sain", sain, 1000, Set.of("*"), null);
        ajouter("lent", lent, 4, Set.of("*"), null);
        assertThat(concentrateur.nombre()).isEqualTo(2);
        assertThat(metrics.clients()).isEqualTo(2);

        long dureeMax = 0;
        for (int i = 0; i < 200; i++) {
            EvenementTempsReel e = EvenementTempsReel.chaine((long) i, "APP");
            long debut = System.nanoTime();
            concentrateur.diffuser(e, new TextMessage("e" + i));
            dureeMax = Math.max(dureeMax, System.nanoTime() - debut);
        }
        assertThat(TimeUnit.NANOSECONDS.toMillis(dureeMax)).as("diffuser ne bloque jamais").isLessThan(100);

        assertThat(concentrateur.nombre()).as("le client lent est retiré").isEqualTo(1);
        assertThat(metrics.clients()).isEqualTo(1);
        assertThat(perdus(TempsReelMetrics.CLIENT_LENT)).isGreaterThanOrEqualTo(1);
        attendre(() -> lent.fermetures.size() == 1);
        assertThat(lent.fermetures.get(0).getCode()).isEqualTo(CloseStatus.SESSION_NOT_RELIABLE.getCode());
        attendre(() -> sain.recus.size() == 200);
        lent.debloque.countDown();
    }

    @Test
    void uneSessionDontLEnvoiEchoueEstRetireeEtComptee() throws Exception {
        Canal casse = new Canal() {
            @Override
            public void envoyer(WebSocketMessage<?> message) throws IOException {
                throw new IOException("réseau coupé");
            }
        };
        Canal sain = new Canal();
        ajouter("casse", casse, 10, Set.of("*"), null);
        ajouter("sain", sain, 10, Set.of("*"), null);

        concentrateur.diffuser(EvenementTempsReel.chaine(1L, "APP"), new TextMessage("x"));

        attendre(() -> concentrateur.nombre() == 1);
        assertThat(concentrateur.session("casse")).isNull();
        assertThat(perdus(TempsReelMetrics.ENVOI)).isEqualTo(1);
        attendre(() -> sain.recus.size() == 1);
    }

    @Test
    void laDiffusionRespecteLAclEtLAbonnement() throws Exception {
        Canal fin = new Canal();
        Canal rh = new Canal();
        SessionTempsReel sessionFin = ajouter("fin", fin, 10, Set.of("ENV:FIN"), null);
        ajouter("rh", rh, 10, Set.of("ENV:RH"), null);

        concentrateur.diffuser(EvenementTempsReel.chaine(1L, "FIN", "FIN"), new TextMessage("pour-fin"));
        concentrateur.diffuser(EvenementTempsReel.chaine(2L, "RH", "RH"), new TextMessage("pour-rh"));
        sessionFin.abonner(Set.of(99L));
        concentrateur.diffuser(EvenementTempsReel.chaine(1L, "FIN", "FIN"), new TextMessage("filtre-par-abonnement"));

        attendre(() -> fin.recus.size() == 1 && rh.recus.size() == 1);
        assertThat(fin.recus.get(0).getPayload()).isEqualTo("pour-fin");
        assertThat(rh.recus.get(0).getPayload()).isEqualTo("pour-rh");
    }

    @Test
    void leBattementEnvoieUnPingATousEtDeconnecteUneFilePleine() throws Exception {
        Canal sain = new Canal();
        Canal lent = new Canal();
        lent.bloquer = true;
        ajouter("sain", sain, 10, Set.of("*"), null);
        ajouter("lent", lent, 2, Set.of("*"), null);

        for (int i = 0; i < 10; i++) {
            concentrateur.battement();
        }

        attendre(() -> sain.recus.size() == 10);
        assertThat(sain.recus).allMatch(m -> m instanceof PingMessage);
        assertThat(concentrateur.session("lent")).as("file pleine : déconnecté").isNull();
        lent.debloque.countDown();
    }

    @Test
    void leBalayageFermeLesJetonsExpiresEtLesSessionsMuettes() throws Exception {
        Instant echeance = Instant.parse("2026-11-09T12:00:00Z");
        Canal expire = new Canal();
        Canal muet = new Canal();
        Canal vivant = new Canal();
        ajouter("expire", expire, 10, Set.of("*"), echeance);
        SessionTempsReel sessionMuette = ajouter("muet", muet, 10, Set.of("*"), null);
        SessionTempsReel sessionVivante = ajouter("vivant", vivant, 10, Set.of("*"), echeance.plusSeconds(3600));

        concentrateur.balayer(echeance.minusSeconds(1), TimeUnit.SECONDS.toNanos(60));
        assertThat(concentrateur.nombre()).as("rien d'expiré ni de muet").isEqualTo(3);

        Thread.sleep(80);
        sessionVivante.signeDeVie();
        concentrateur.balayer(echeance, TimeUnit.MILLISECONDS.toNanos(50));

        assertThat(concentrateur.session("expire")).isNull();
        assertThat(concentrateur.session("muet")).isNull();
        assertThat(concentrateur.session("vivant")).isNotNull();
        attendre(() -> expire.fermetures.size() == 1 && muet.fermetures.size() == 1);
        assertThat(expire.fermetures.get(0).getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
        assertThat(expire.fermetures.get(0).getReason()).isEqualTo("jeton expiré");
        assertThat(muet.fermetures.get(0).getReason()).isEqualTo("client muet");
        assertThat(sessionMuette.estFermee()).isTrue();
        assertThat(vivant.fermetures).isEmpty();
        assertThat(metrics.clients()).isEqualTo(1);
    }

    @Test
    void lArretFermeToutesLesSessions() throws Exception {
        Canal a = new Canal();
        Canal b = new Canal();
        ajouter("a", a, 10, Set.of("*"), null);
        ajouter("b", b, 10, Set.of("*"), null);
        concentrateur.arreter();
        assertThat(concentrateur.nombre()).isZero();
        attendre(() -> a.fermetures.size() == 1 && b.fermetures.size() == 1);
        assertThat(a.fermetures.get(0).getCode()).isEqualTo(CloseStatus.GOING_AWAY.getCode());
    }
}
