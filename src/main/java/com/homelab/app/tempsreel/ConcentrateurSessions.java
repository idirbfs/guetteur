package com.homelab.app.tempsreel;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.homelab.app.securite.VersionSecuriteRepository;
import com.homelab.app.web.AppAuth;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.springframework.security.core.Authentication;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;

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

    /** Lecture de la version de sécurité ; {@code SANS_SUIVI} quand la sécurité est désactivée. */
    private final LongSupplier versionSecurite;
    /** Recalcule les droits d'une authentification (une fois par utilisateur et par battement). */
    private final Function<Authentication, SessionTempsReel.DroitsSession> calculateur;

    @Autowired
    public ConcentrateurSessions(TempsReelMetrics metrics, AppAuth auth, VersionSecuriteRepository versions) {
        this(metrics, () -> auth.isEnabled() ? versions.lire() : SessionTempsReel.SANS_SUIVI,
                a -> new SessionTempsReel.DroitsSession(auth.applicationsLisibles(a, TypeDroit.PRODUCTION),
                        auth.possedeGlobal(a, TypeDroit.AGENT, ActionDroit.READ)));
    }

    ConcentrateurSessions(TempsReelMetrics metrics) {
        this(metrics, () -> SessionTempsReel.SANS_SUIVI, null);
    }

    ConcentrateurSessions(TempsReelMetrics metrics, LongSupplier versionSecurite,
                          Function<Authentication, SessionTempsReel.DroitsSession> calculateur) {
        this.metrics = metrics;
        this.versionSecurite = versionSecurite;
        this.calculateur = calculateur;
    }

    /** Version de sécurité courante (à lire AVANT de calculer les droits d'une session qui s'ouvre). */
    long versionSecurite() {
        return versionSecurite.getAsLong();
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

    /** Diffusion locale d'un événement complet : la trame JSON n'est construite que s'il y a des clients. */
    void diffuser(EvenementTempsReel evenement) {
        if (!sessions.isEmpty()) {
            diffuser(evenement, new TextMessage(evenement.versJson()));
        }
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

    /**
     * Ping WebSocket (niveau protocole : le navigateur répond Pong seul) à chaque session, par la même file que
     * les événements ; une file pleine déconnecte ce client. Garde aussi les connexions ouvertes à travers Nginx.
     */
    void battement() {
        if (sessions.isEmpty()) {
            return;
        }
        long version = versionSecurite.getAsLong(); // une seule lecture par passage, comparée à toutes les sessions
        Map<String, SessionTempsReel.DroitsSession> parUtilisateur = new HashMap<>();
        for (SessionTempsReel session : sessions.values()) {
            if (session.droitsPerimes(version)) {
                if (droitsChanges(session, version, parUtilisateur)) {
                    retirer(session);
                    session.fermer(new CloseStatus(4401, "Droits modifiés"));
                    log.debug("Client temps réel {} fermé : droits modifiés", session.id());
                    continue;
                }
            }
            if (!session.offrir(new PingMessage())) {
                deconnecterClientLent(session);
            }
        }
    }

    /**
     * La version a changé : recalcule les droits de l'utilisateur de la session (une fois par utilisateur et par
     * passage). Vrai si ils diffèrent (la session doit être fermée) ; sinon la session passe à la version courante.
     */
    private boolean droitsChanges(SessionTempsReel session, long version,
                                  Map<String, SessionTempsReel.DroitsSession> parUtilisateur) {
        Authentication auth = session.authentification();
        if (auth == null || calculateur == null) {
            return true; // droits invérifiables : fermeture prudente, le client se reconnecte
        }
        SessionTempsReel.DroitsSession actuels = parUtilisateur.computeIfAbsent(auth.getName(), k -> calculateur.apply(auth));
        if (actuels.equals(session.droits())) {
            session.versionSecuriteVue(version);
            return false;
        }
        return true;
    }

    /**
     * Ferme les sessions dont le jeton est arrivé à échéance (le client se reconnecte avec un jeton renouvelé) et
     * celles qui n'ont plus donné signe de vie (ni message ni Pong) depuis {@code delaiMuetNanos}.
     */
    void balayer(Instant maintenant, long delaiMuetNanos) {
        for (SessionTempsReel session : sessions.values()) {
            if (session.estExpiree(maintenant)) {
                retirer(session);
                session.fermer(CloseStatus.POLICY_VIOLATION.withReason("jeton expiré"));
                log.debug("Client temps réel {} fermé : jeton expiré", session.id());
            } else if (session.estMuette(delaiMuetNanos)) {
                retirer(session);
                session.fermer(CloseStatus.SESSION_NOT_RELIABLE.withReason("client muet"));
                log.debug("Client temps réel {} fermé : aucun signe de vie", session.id());
            }
        }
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
