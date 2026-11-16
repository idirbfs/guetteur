package com.homelab.app.agent;

import com.homelab.app.agent.protocole.CodecMessages;
import com.homelab.app.agent.protocole.MessageAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;

/**
 * Connexion WebSocket d'un agent sur cette réplique. Les envois passent par une session décorée qui les sérialise
 * ({@code ConcurrentWebSocketSessionDecorator} : l'envoi d'une session WebSocket n'est pas sûr entre fils), avec un
 * délai et un tampon bornés : un agent qui n'avale plus est déconnecté au lieu de bloquer l'appelant.
 *
 * <p>La session est « accueillie » une fois son BONJOUR accepté et enregistré en base ; avant, elle n'est pas
 * l'agent connecté ici ({@link AgentRegistry#session}) et ne reçoit aucun ordre. Ne porte jamais le jeton ; l'empreinte
 * vue à la poignée de main (pour les UPDATE ciblés) n'apparaît ni dans {@link #toString()} ni dans un journal.
 */
public final class SessionAgent {

    private static final Logger log = LoggerFactory.getLogger(SessionAgent.class);

    private final WebSocketSession ws;
    private final Long agentId;
    private final String empreinte;
    /** Sérialise l'accueil (BIENVENUE) et les messages poussés par un événement (SUSPENSION) : voir AgentRegistry. */
    private final Object verrou = new Object();
    /** Capacités annoncées au BONJOUR de CETTE session (immuable une fois posée, avant l'inscription). */
    private volatile Set<String> capacites = Set.of();
    private volatile boolean accueillie;
    private volatile boolean terminee;
    private volatile long dernierMessageNanos = System.nanoTime();

    SessionAgent(WebSocketSession ws, Long agentId, String empreinte) {
        this.ws = Objects.requireNonNull(ws, "ws");
        this.agentId = Objects.requireNonNull(agentId, "agentId");
        this.empreinte = Objects.requireNonNull(empreinte, "empreinte");
    }

    void definirCapacites(Set<String> annoncees) {
        this.capacites = Set.copyOf(annoncees);
    }

    /** Vrai si cette session a annoncé la capacité à son BONJOUR. */
    public boolean aCapacite(String nom) {
        return capacites.contains(nom);
    }

    /** Identifiant de la session WebSocket (celui écrit dans {@code agent.session_id}). */
    public String id() {
        return ws.getId();
    }

    public Long agentId() {
        return agentId;
    }

    /** BONJOUR accepté et session enregistrée en base. */
    public boolean estAccueillie() {
        return accueillie;
    }

    /** Fermeture entièrement traitée (retrait du registre et nettoyage en base compris). */
    public boolean estTerminee() {
        return terminee;
    }

    public boolean estOuverte() {
        return ws.isOpen();
    }

    /**
     * Envoie un message du protocole. Faux si la session est fermée ou si l'envoi échoue (la session est alors
     * fermée : l'agent se reconnectera). Ne lève jamais.
     */
    public boolean envoyer(MessageAgent message) {
        return envoyerTrame(new TextMessage(CodecMessages.ecrire(message)));
    }

    /** Ping WebSocket (l'agent répond Pong seul) ; garde la connexion ouverte à travers l'ingress. */
    boolean pinger() {
        return envoyerTrame(new PingMessage());
    }

    private boolean envoyerTrame(WebSocketMessage<?> trame) {
        if (!ws.isOpen()) {
            return false;
        }
        try {
            ws.sendMessage(trame);
            return true;
        } catch (IOException | RuntimeException e) {
            // la classe seule : le message d'une exception réseau peut citer une adresse
            log.debug("Envoi en échec vers l'agent {} ({})", agentId, e.getClass().getSimpleName());
            fermer(CloseStatus.SESSION_NOT_RELIABLE.withReason("envoi en échec"));
            return false;
        }
    }

    /** Ferme la connexion (idempotent, ne lève jamais). */
    public void fermer(CloseStatus statut) {
        try {
            if (ws.isOpen()) {
                ws.close(statut);
            }
        } catch (IOException | RuntimeException e) {
            log.debug("Fermeture de la session de l'agent {} : {}", agentId, e.getClass().getSimpleName());
        }
    }

    /** Signe de vie de l'agent (BONJOUR accepté, battement valide). */
    void signeDeVie() {
        dernierMessageNanos = System.nanoTime();
    }

    /** Vrai si aucun signe de vie depuis au moins {@code silenceMaxNanos} (depuis l'ouverture s'il n'y en a eu aucun). */
    boolean estMuette(long silenceMaxNanos) {
        return System.nanoTime() - dernierMessageNanos >= silenceMaxNanos;
    }

    String empreinte() {
        return empreinte;
    }

    Object verrou() {
        return verrou;
    }

    void marquerAccueillie() {
        accueillie = true;
    }

    void marquerTerminee() {
        terminee = true;
    }

    @Override
    public String toString() {
        return "SessionAgent{agentId=" + agentId + ", session=" + id() + ", accueillie=" + accueillie + "}";
    }
}
