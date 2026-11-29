package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un client lent, bloqué ou disparu n'a aucun effet sur le moteur ni sur les autres clients : l'émission ne bloque
 * jamais, le client fautif est déconnecté, les autres reçoivent tout, dans l'ordre.
 */
@TestPropertySource(properties = {
        "scheduler.realtime.send-timeout-ms=500",
        "scheduler.realtime.session-queue-size=64",
})
class RobustesseTempsReelTest extends AbstractTempsReelTest {

    @Autowired ConcentrateurSessions sessions;
    @Autowired MeterRegistry registre;

    private double perdus(String raison) {
        return registre.get("scheduler_realtime_events_lost_total").tag("raison", raison).counter().count();
    }

    private static void attendre(java.util.function.BooleanSupplier condition, long delaiMs) throws InterruptedException {
        long fin = System.currentTimeMillis() + delaiMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < fin) {
            Thread.sleep(10);
        }
    }

    /** Client brut : ouvre la poignée de main WebSocket puis ne lit plus jamais rien. */
    private Socket clientQuiNeLitPlus() throws Exception {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(1024); // fenêtre de réception minimale : les tampons se remplissent vite
        socket.connect(new InetSocketAddress("localhost", port), 5000);
        socket.getOutputStream().write(("GET /api/v1/ws/events HTTP/1.1\r\nHost: localhost:" + port
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        InputStream in = socket.getInputStream();
        StringBuilder entete = new StringBuilder();
        while (!entete.toString().endsWith("\r\n\r\n")) {
            int octet = in.read();
            if (octet < 0) {
                throw new IllegalStateException("connexion fermée pendant la poignée de main");
            }
            entete.append((char) octet);
        }
        assertThat(entete.toString()).startsWith("HTTP/1.1 101");
        return socket;
    }

    @Test
    void unClientAbandonneNeGeneNiLesAutresNiLEmission() throws Exception {
        ClientWs parti = connecter();
        ClientWs reste = connecter();
        try {
            int avant = sessions.nombre();
            parti.abandonner();
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));
            assertThat(reste.suivante(5000).get("chainId").asLong()).isEqualTo(chaine);

            attendre(() -> sessions.nombre() < avant, 10_000);
            assertThat(sessions.nombre()).as("la session abandonnée est retirée").isEqualTo(avant - 1);
            // et l'émission continue
            long suivante = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(suivante, "APP")));
            assertThat(reste.suivante(5000).get("chainId").asLong()).isEqualTo(suivante);
        } finally {
            reste.fermer();
        }
    }

    @Test
    void unClientBloqueEstDeconnecteSansRalentirLEmissionNiPerturberLesAutres() throws Exception {
        ClientWs sain = connecter();
        Socket bloque = clientQuiNeLitPlus();
        try {
            attendre(() -> sessions.nombre() >= 2, 5000);
            int avecBloque = sessions.nombre();
            double perdusAvant = perdus(TempsReelMetrics.CLIENT_LENT) + perdus(TempsReelMetrics.ENVOI);

            // lots flux contrôlé : le client sain suit, le client bloqué finit par saturer ses tampons
            int lot = 30; // inférieur à la file de session (64) : un client sain absorbe un lot sans être pris pour un client lent
            long dureeMax = 0;
            long total = 0;
            List<Long> attendus = new ArrayList<>();
            java.util.Set<Long> ensembleAttendu = new java.util.HashSet<>();
            long fin = System.currentTimeMillis() + 90_000;
            while (sessions.nombre() >= avecBloque && System.currentTimeMillis() < fin) {
                long debut = System.nanoTime();
                for (int i = 0; i < lot; i++) {
                    long chaine = idUnique();
                    attendus.add(chaine);
                    ensembleAttendu.add(chaine);
                    publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));
                }
                dureeMax = Math.max(dureeMax, System.nanoTime() - debut);
                total += lot;
                long cible = total;
                attendre(() -> sain.recus.size() >= cible, 10_000);
            }

            assertThat(sessions.nombre()).as("le client bloqué a été déconnecté").isLessThan(avecBloque);
            assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(dureeMax))
                    .as("publier ne bloque jamais, même avec un client bloqué").isLessThan(500);
            assertThat(perdus(TempsReelMetrics.CLIENT_LENT) + perdus(TempsReelMetrics.ENVOI))
                    .as("la déconnexion est comptée").isGreaterThan(perdusAvant);

            // le client sain a tout reçu, dans l'ordre
            List<Long> recus = new ArrayList<>();
            attendre(() -> sain.recus.size() >= attendus.size(), 20_000);
            for (JsonNode trame : sain.videLaFile()) {
                if (!trame.hasNonNull("chainId")) {
                    continue; // annonce périodique sans chaîne (INSTANCE_UPDATED, RUNS_UPDATED) : hors du sujet
                }
                long chaine = trame.get("chainId").asLong();
                if (ensembleAttendu.contains(chaine)) {
                    recus.add(chaine);
                }
            }
            assertThat(recus).isEqualTo(attendus);
        } finally {
            bloque.close();
            sain.fermer();
        }
    }
}
