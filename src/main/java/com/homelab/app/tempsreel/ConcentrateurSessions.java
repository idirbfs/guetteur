package com.homelab.app.tempsreel;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Registre des sessions WebSocket de cette réplique et diffusion locale. Aucun appel réseau n'est fait ici :
 * {@link #diffuser} ne fait que déposer la trame dans la file bornée de chaque session concernée.
 */
@Component
public class ConcentrateurSessions {

    private static final Logger log = LoggerFactory.getLogger(ConcentrateurSessions.class);

    private final Map<String, SessionTempsReel> sessions = new ConcurrentHashMap<>();
    private final TempsReelMetrics metrics;
    /** Un thread virtuel par envoi : un client qui bloque n'occupe aucun thread de la plateforme. */
    private final ExecutorService executeurEnvoi = Executors.newVirtualThreadPerTaskExecutor();

    public ConcentrateurSessions(TempsReelMetrics metrics) {
        this.metrics = metrics;
    }

    ExecutorService executeurEnvoi() {
        return executeurEnvoi;
    }

    /** Nombre de clients connectés à cette réplique. */
    public int nombre() {
        return sessions.size();
    }

    void enregistrer(SessionTempsReel session) {
        if (sessions.putIfAbsent(session.id(), session) == null) {
            metrics.clientConnecte();
        }
    }

    SessionTempsReel session(String id) {
        return sessions.get(id);
    }

    /** Retire une session (idempotent : la fermeture, l'échec d'envoi et la déconnexion peuvent se cumuler). */
    void retirer(SessionTempsReel session) {
        if (sessions.remove(session.id(), session)) {
            metrics.clientDeconnecte();
        }
    }

    void retirer(String id) {
        SessionTempsReel session = sessions.get(id);
        if (session != null) {
            retirer(session);
        }
    }

    /** Appelé par la session quand un envoi échoue : elle est retirée, les autres ne sont pas touchées. */
    void echecSession(SessionTempsReel session, String raison) {
        retirer(session);
        metrics.perte(TempsReelMetrics.ENVOI);
        log.debug("Session temps réel {} retirée ({})", session.id(), raison);
    }

    /** Dépose la trame chez chaque session abonnée et autorisée ; une file pleine déconnecte ce client seul. */
    void diffuser(EvenementTempsReel evenement, TextMessage trame) {
        for (SessionTempsReel session : sessions.values()) {
            if (!session.accepte(evenement)) {
                continue;
            }
            if (session.offrir(trame)) {
                metrics.trameEnvoyee();
            } else {
                deconnecterClientLent(session);
            }
        }
    }

    void deconnecterClientLent(SessionTempsReel session) {
        metrics.perte(TempsReelMetrics.CLIENT_LENT);
        retirer(session);
        session.fermer(CloseStatus.SESSION_NOT_RELIABLE.withReason("client trop lent"));
        log.warn("Client temps réel {} déconnecté : file d'envoi pleine", session.id());
    }

    @PreDestroy
    void arreter() {
        for (SessionTempsReel session : sessions.values()) {
            retirer(session);
            session.fermer(CloseStatus.GOING_AWAY.withReason("arrêt du serveur"));
        }
        executeurEnvoi.shutdown();
    }
}
