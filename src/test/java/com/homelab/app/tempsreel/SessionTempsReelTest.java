package com.homelab.app.tempsreel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Une session isole son client : file bornée, ordre conservé, aucun envoi bloquant sur le thread appelant. */
class SessionTempsReelTest {

    private final ExecutorService executeur = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void arreter() {
        executeur.shutdownNow();
    }

    /** Canal de test : enregistre les envois, peut bloquer ou échouer. */
    private static final class CanalDeTest implements SessionTempsReel.Canal {
        final List<String> envoyes = new CopyOnWriteArrayList<>();
        final CountDownLatch debloque = new CountDownLatch(1);
        final CountDownLatch envoiCommence = new CountDownLatch(1);
        final List<CloseStatus> fermetures = new CopyOnWriteArrayList<>();
        volatile boolean bloquer;
        volatile boolean echouer;

        @Override
        public void envoyer(WebSocketMessage<?> message) throws IOException {
            envoiCommence.countDown();
            if (bloquer) {
                try {
                    debloque.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrompu");
                }
            }
            if (echouer) {
                throw new IOException("client parti");
            }
            envoyes.add(String.valueOf(message.getPayload()));
        }

        @Override
        public void fermer(CloseStatus statut) {
            fermetures.add(statut);
        }
    }

    private SessionTempsReel session(CanalDeTest canal, int taille, Set<String> acces, Instant echeance,
                                     List<String> echecs) {
        return new SessionTempsReel("s", canal, acces, echeance, taille, executeur,
                (s, raison) -> echecs.add(raison));
    }

    private static EvenementTempsReel evenement(long chaine, String code) {
        return EvenementTempsReel.chaine(chaine, code, code);
    }

    @Test
    void lOrdreDesTramesEstConserve() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        SessionTempsReel session = session(canal, 1000, Set.of("*"), null, new ArrayList<>());
        for (int i = 0; i < 500; i++) {
            assertThat(session.offrir(new TextMessage("m" + i))).isTrue();
        }
        long fin = System.currentTimeMillis() + 5000;
        while (canal.envoyes.size() < 500 && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
        assertThat(canal.envoyes).hasSize(500);
        for (int i = 0; i < 500; i++) {
            assertThat(canal.envoyes.get(i)).isEqualTo("m" + i);
        }
    }

    @Test
    void unClientQuiNAvalePlusSaFileEstRefuseSansJamaisBloquerLAppelant() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        canal.bloquer = true;
        SessionTempsReel session = session(canal, 4, Set.of("*"), null, new ArrayList<>());

        assertThat(session.offrir(new TextMessage("premier"))).isTrue();
        assertThat(canal.envoiCommence.await(5, TimeUnit.SECONDS)).as("l'envoi est bloqué chez le client").isTrue();

        int acceptees = 0;
        long dureeMax = 0;
        for (int i = 0; i < 50; i++) {
            long debut = System.nanoTime();
            boolean ok = session.offrir(new TextMessage("m" + i));
            dureeMax = Math.max(dureeMax, System.nanoTime() - debut);
            if (ok) {
                acceptees++;
            }
        }
        assertThat(acceptees).as("la file bornée à 4 refuse le reste").isEqualTo(4);
        assertThat(TimeUnit.NANOSECONDS.toMillis(dureeMax)).as("jamais d'attente côté appelant").isLessThan(100);
        canal.debloque.countDown();
    }

    @Test
    void unEnvoiEnEchecRetireLaSessionUneSeuleFoisEtLesOffresSuivantesSontIgnorees() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        canal.echouer = true;
        List<String> echecs = new CopyOnWriteArrayList<>();
        SessionTempsReel session = session(canal, 10, Set.of("*"), null, echecs);

        session.offrir(new TextMessage("a"));
        long fin = System.currentTimeMillis() + 5000;
        while (echecs.isEmpty() && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
        assertThat(echecs).containsExactly("envoi");
        assertThat(session.estFermee()).isTrue();
        // plus personne à servir : accepté et jeté, ni exception ni nouvel échec
        assertThat(session.offrir(new TextMessage("b"))).isTrue();
        Thread.sleep(100);
        assertThat(echecs).hasSize(1);
        assertThat(canal.envoyes).isEmpty();
    }

    @Test
    void laFermetureEstAsynchroneEtIdempotente() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        SessionTempsReel session = session(canal, 10, Set.of("*"), null, new ArrayList<>());
        session.fermer(CloseStatus.POLICY_VIOLATION.withReason("jeton expiré"));
        session.fermer(CloseStatus.NORMAL);
        long fin = System.currentTimeMillis() + 5000;
        while (canal.fermetures.isEmpty() && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
        assertThat(canal.fermetures).hasSize(1);
        assertThat(canal.fermetures.get(0).getCode()).isEqualTo(1008);
        assertThat(session.estFermee()).isTrue();
    }

    @Test
    void abonnementEtAclSontAppliquesALaLivraison() {
        CanalDeTest canal = new CanalDeTest();
        SessionTempsReel toutes = session(canal, 10, Set.of("*"), null, new ArrayList<>());
        SessionTempsReel fin = session(canal, 10, Set.of("ENV:FIN"), null, new ArrayList<>());
        SessionTempsReel aucune = session(canal, 10, Set.of(), null, new ArrayList<>());

        assertThat(toutes.accepte(evenement(1, "FIN"))).isTrue();
        assertThat(toutes.accepte(evenement(1, null))).as("sans restriction, code inconnu accepté").isTrue();
        assertThat(fin.accepte(evenement(1, "FIN"))).isTrue();
        assertThat(fin.accepte(evenement(1, "RH"))).isFalse();
        assertThat(fin.accepte(evenement(1, null))).as("code inconnu : jamais pour une session restreinte").isFalse();
        assertThat(aucune.accepte(evenement(1, "FIN"))).isFalse();

        fin.abonner(Set.of(2L));
        assertThat(fin.accepte(evenement(1, "FIN"))).as("chaîne non abonnée").isFalse();
        assertThat(fin.accepte(evenement(2, "FIN"))).isTrue();
        fin.abonner(Set.of());
        assertThat(fin.accepte(evenement(1, "FIN"))).as("abonnement vide = toutes").isTrue();
        toutes.abonner(Set.of(2L));
        assertThat(toutes.accepte(evenement(1, "RH"))).isFalse();
        toutes.abonner(null);
        assertThat(toutes.accepte(evenement(1, "RH"))).isTrue();
    }

    @Test
    void expirationEtSilence() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        Instant echeance = Instant.parse("2026-11-09T12:00:00Z");
        SessionTempsReel avecJeton = session(canal, 10, Set.of("*"), echeance, new ArrayList<>());
        SessionTempsReel sansJeton = session(canal, 10, Set.of("*"), null, new ArrayList<>());

        assertThat(avecJeton.estExpiree(echeance.minusSeconds(1))).isFalse();
        assertThat(avecJeton.estExpiree(echeance)).as("à l'échéance exacte").isTrue();
        assertThat(avecJeton.estExpiree(echeance.plusSeconds(1))).isTrue();
        assertThat(sansJeton.estExpiree(Instant.MAX.minusSeconds(1))).isFalse();

        assertThat(sansJeton.estMuette(TimeUnit.SECONDS.toNanos(5))).isFalse();
        Thread.sleep(60);
        assertThat(sansJeton.estMuette(TimeUnit.MILLISECONDS.toNanos(30))).isTrue();
        sansJeton.signeDeVie();
        assertThat(sansJeton.estMuette(TimeUnit.MILLISECONDS.toNanos(30))).isFalse();
    }

    @Test
    void touteAutreOffreApresDeuxEchecsNeCompteQuUneFois() throws Exception {
        CanalDeTest canal = new CanalDeTest();
        canal.echouer = true;
        AtomicInteger echecs = new AtomicInteger();
        SessionTempsReel session = new SessionTempsReel("s", canal, Set.of("*"), null, 100, executeur,
                (s, raison) -> echecs.incrementAndGet());
        for (int i = 0; i < 20; i++) {
            session.offrir(new TextMessage("m" + i));
        }
        Thread.sleep(200);
        assertThat(echecs.get()).isEqualTo(1);
    }
}
