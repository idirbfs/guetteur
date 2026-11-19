package com.homelab.app.tempsreel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Droits du canal temps réel : filtre par application, droit agents, fermeture au changement de version. */
class TempsReelDroitsTest {

    private static final Executor DIRECT = Runnable::run;

    private final AtomicLong version = new AtomicLong(5);
    private final AtomicInteger lectures = new AtomicInteger();
    private final AtomicInteger recalculs = new AtomicInteger();
    private final java.util.Map<String, SessionTempsReel.DroitsSession> droitsActuels = new java.util.concurrent.ConcurrentHashMap<>();

    private final ConcentrateurSessions concentrateur = new ConcentrateurSessions(
            new TempsReelMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
            () -> {
                lectures.incrementAndGet();
                return version.get();
            },
            a -> {
                recalculs.incrementAndGet();
                return droitsActuels.get(a.getName());
            });

    private static org.springframework.security.core.Authentication auth(String nom) {
        return new org.springframework.security.authentication.TestingAuthenticationToken(nom, "x");
    }

    private static class Canal implements SessionTempsReel.Canal {
        final List<CloseStatus> fermetures = new CopyOnWriteArrayList<>();

        @Override
        public void envoyer(WebSocketMessage<?> message) {
        }

        @Override
        public void fermer(CloseStatus statut) {
            fermetures.add(statut);
        }
    }

    private SessionTempsReel session(String id, Canal canal, Set<String> apps, boolean agents, long versionOuverture) {
        SessionTempsReel s = new SessionTempsReel(id, canal, apps, agents, auth(id.replaceAll("[0-9]+$", "")), versionOuverture, null, 10, DIRECT,
                concentrateur::echecSession);
        concentrateur.enregistrer(s);
        return s;
    }

    @AfterEach
    void arreter() {
        concentrateur.arreter();
    }

    @Test
    void evenementsDAutreApplicationNonRecus() {
        SessionTempsReel s = session("s", new Canal(), Set.of("ENV:FIN"), false, 5);
        assertThat(s.accepte(EvenementTempsReel.chaine(1L, "FIN", "FIN"))).isTrue();
        assertThat(s.accepte(EvenementTempsReel.chaine(1L, "RH", "RH"))).isFalse();
    }

    @Test
    void evenementsAgentsSansDroitNonRecus() {
        Instant t = Instant.parse("2026-11-15T10:00:00Z");
        // applications « * » mais pas de droit agents : rien ; droit agents sans application : reçu
        assertThat(session("a", new Canal(), Set.of("*"), false, 5).accepte(EvenementTempsReel.agent(1L).avecTs(t))).isFalse();
        assertThat(session("b", new Canal(), Set.of(), true, 5).accepte(EvenementTempsReel.agent(1L).avecTs(t))).isTrue();
    }

    @Test
    void sessionFermeeQuandDroitsChangent() {
        Canal change = new Canal();
        Canal inchange = new Canal();
        Canal sansSuivi = new Canal();
        session("change", change, Set.of("ENV:FIN"), false, 5);
        session("inchange", inchange, Set.of("ENV:FIN"), false, 5);
        session("ouvert", sansSuivi, Set.of("*"), true, SessionTempsReel.SANS_SUIVI);
        droitsActuels.put("change", new SessionTempsReel.DroitsSession(Set.of("ENV:FIN", "ENV:RH"), false));
        droitsActuels.put("inchange", new SessionTempsReel.DroitsSession(Set.of("ENV:FIN"), false));
        version.set(6);

        concentrateur.battement();

        assertThat(change.fermetures).hasSize(1);
        assertThat(change.fermetures.get(0).getCode()).isEqualTo(4401);
        assertThat(change.fermetures.get(0).getReason()).isEqualTo("Droits modifiés");
        assertThat(concentrateur.session("change")).isNull();
        assertThat(inchange.fermetures).as("droits identiques : reste ouverte").isEmpty();
        assertThat(concentrateur.session("inchange")).isNotNull();
        assertThat(sansSuivi.fermetures).as("sécurité désactivée : jamais fermée").isEmpty();
        assertThat(lectures.get()).as("une seule lecture de la version par battement").isEqualTo(1);

        recalculs.set(0);
        concentrateur.battement(); // la version vue est à jour : plus aucun recalcul
        assertThat(recalculs.get()).isZero();
    }

    @Test
    void recalculUneSeuleFoisParUtilisateurEtParPassage() {
        session("alice1", new Canal(), Set.of("ENV:FIN"), false, 5);
        session("alice2", new Canal(), Set.of("ENV:FIN"), false, 5);
        droitsActuels.put("alice", new SessionTempsReel.DroitsSession(Set.of("ENV:FIN"), false));
        version.set(6);
        concentrateur.battement();
        assertThat(recalculs.get()).isEqualTo(1);
        assertThat(concentrateur.session("alice1")).isNotNull();
        assertThat(concentrateur.session("alice2")).isNotNull();
    }
}
