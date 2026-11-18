package com.homelab.app.tempsreel;

import org.springframework.security.core.Authentication;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Une connexion cliente : abonnement, droits d'accès, échéance du jeton et file d'envoi bornée.
 *
 * <p>Les trames ne sont jamais envoyées par l'appelant : elles sont déposées dans une file bornée, vidée par une
 * tâche exécutée sur un thread virtuel, <b>un envoi à la fois</b> (l'ordre est conservé, et un WebSocket n'accepte
 * pas deux écritures simultanées). Un client qui n'avale plus ses trames remplit sa file : {@link #offrir} renvoie
 * alors {@code false} et le concentrateur le déconnecte, sans jamais bloquer ni ralentir celui qui diffuse.
 */
final class SessionTempsReel {

    /** Droits utiles au canal : applications lisibles ({@code PRODUCTION:READ}) et lecture des agents. */
    record DroitsSession(Set<String> applications, boolean lectureAgents) {
    }

    /** Canal réel d'une session (un WebSocket) ; remplaçable dans les tests. */
    interface Canal {
        void envoyer(WebSocketMessage<?> message) throws IOException;

        void fermer(CloseStatus statut) throws IOException;
    }

    /** Valeur de version signifiant « sécurité désactivée » : les droits ne sont pas suivis. */
    static final long SANS_SUIVI = -1;

    private final String id;
    private final Canal canal;
    private final Set<String> acces;
    private final boolean lectureAgents;
    private final Authentication authentification;
    private volatile long versionSecurite;
    private final Instant echeance;
    private final ArrayBlockingQueue<WebSocketMessage<?>> file;
    private final Executor executeur;
    private final BiConsumer<SessionTempsReel, String> surEchec;
    private final AtomicBoolean envoiEnCours = new AtomicBoolean();
    private final AtomicBoolean fermee = new AtomicBoolean();
    private volatile Set<Long> abonnes;
    private volatile long dernierSigneNanos = System.nanoTime();

    /** Session sans suivi des droits : agents visibles si l'accès est sans restriction, jamais fermée au changement de droits. */
    SessionTempsReel(String id, Canal canal, Set<String> acces, Instant echeance, int tailleFile,
                     Executor executeur, BiConsumer<SessionTempsReel, String> surEchec) {
        this(id, canal, acces, acces.contains("*"), null, SANS_SUIVI, echeance, tailleFile, executeur, surEchec);
    }

    /**
     * @param acces           applications dont la session reçoit les événements de production ({@code PRODUCTION:READ})
     * @param lectureAgents   droit {@code GLOBAL:AGENT:READ} : reçoit {@code AGENT_UPDATED}
     * @param versionSecurite version de sécurité vue à l'ouverture ({@link #SANS_SUIVI} : jamais fermée pour ce motif)
     */
    SessionTempsReel(String id, Canal canal, Set<String> acces, boolean lectureAgents, Authentication authentification,
                     long versionSecurite, Instant echeance, int tailleFile, Executor executeur, BiConsumer<SessionTempsReel, String> surEchec) {
        this.id = id;
        this.canal = canal;
        this.acces = Set.copyOf(acces);
        this.lectureAgents = lectureAgents;
        this.authentification = authentification;
        this.versionSecurite = versionSecurite;
        this.echeance = echeance;
        this.file = new ArrayBlockingQueue<>(tailleFile);
        this.executeur = executeur;
        this.surEchec = surEchec;
    }

    String id() {
        return id;
    }

    /** Remplace l'abonnement ; {@code null} ou vide = toutes les chaînes lisibles. */
    void abonner(Set<Long> chainIds) {
        this.abonnes = chainIds == null || chainIds.isEmpty() ? null : Set.copyOf(chainIds);
    }

    /** Vrai si l'événement doit être livré : chaîne abonnée (ou aucun abonnement) ET application accessible. */
    boolean accepte(EvenementTempsReel evenement) {
        if (evenement.type() == EvenementTempsReel.Type.RUNS_UPDATED) {
            // indice sans donnée : livré à toute session, les droits s'appliquent à la relecture REST des statistiques
            return true;
        }
        if (evenement.type() == EvenementTempsReel.Type.AGENT_UPDATED
                || evenement.type() == EvenementTempsReel.Type.INSTANCE_UPDATED) {
            // INSTANCE_UPDATED : simple indice sans donnée, même droit que les agents (la lecture REST des instances
            // reste protégée par ADMINISTRATION:READ)
            // les agents ne dépendent d'aucune application ni chaîne : droit global GLOBAL:AGENT:READ (ou sécurité
            // désactivée) ; l'abonnement par chaîne ne s'y applique pas
            return lectureAgents;
        }
        Set<Long> chaines = abonnes;
        if (chaines != null && !chaines.contains(evenement.chainId())) {
            return false;
        }
        // portées lisibles : « * », ancien regroupement, ENV:<code d'environnement> ou APP:<id de la chaîne>
        return acces.contains("*")
                || (evenement.codeApplication() != null && acces.contains(evenement.codeApplication()))
                || (evenement.codeEnvironnement() != null && acces.contains("ENV:" + evenement.codeEnvironnement()))
                || (evenement.chainId() != null && acces.contains("APP:" + evenement.chainId()));
    }

    /**
     * Dépose une trame dans la file d'envoi. {@code false} = file pleine (client trop lent). Une session déjà
     * fermée accepte et jette : il n'y a plus personne à servir, ce n'est pas une perte.
     */
    boolean offrir(WebSocketMessage<?> message) {
        if (fermee.get()) {
            return true;
        }
        if (!file.offer(message)) {
            return false;
        }
        planifier();
        return true;
    }

    private void planifier() {
        if (envoiEnCours.compareAndSet(false, true)) {
            try {
                executeur.execute(this::vider);
            } catch (RejectedExecutionException e) {
                envoiEnCours.set(false); // arrêt de l'application
            }
        }
    }

    private void vider() {
        try {
            WebSocketMessage<?> message;
            while (!fermee.get() && (message = file.poll()) != null) {
                canal.envoyer(message);
            }
        } catch (Exception e) {
            // client parti, délai d'envoi dépassé, session déjà fermée : plus aucun envoi vers cette session
            echec("envoi");
            return;
        }
        envoiEnCours.set(false);
        if (!fermee.get() && !file.isEmpty()) {
            planifier();
        }
    }

    /** Session inutilisable : on la marque fermée et le concentrateur la retire (une seule fois). */
    private void echec(String raison) {
        if (fermee.compareAndSet(false, true)) {
            file.clear();
            surEchec.accept(this, raison);
        }
    }

    /** Fermeture demandée par le serveur ; asynchrone (la poignée de fermeture peut attendre un client bloqué). */
    void fermer(CloseStatus statut) {
        if (!fermee.compareAndSet(false, true)) {
            return;
        }
        file.clear();
        try {
            executeur.execute(() -> {
                try {
                    canal.fermer(statut);
                } catch (Exception ignore) {
                    // déjà fermée ou client injoignable : la session est de toute façon retirée
                }
            });
        } catch (RejectedExecutionException ignore) {
            // arrêt de l'application
        }
    }

    /** Vrai si les droits ont changé depuis l'ouverture (version de sécurité différente de {@code courante}). */
    boolean droitsPerimes(long courante) {
        return versionSecurite != SANS_SUIVI && versionSecurite != courante;
    }

    /** Authentification vue à la poignée de main (recalcul des droits) ; {@code null} sans jeton. */
    Authentication authentification() {
        return authentification;
    }

    /** Droits actuellement portés par la session. */
    DroitsSession droits() {
        return new DroitsSession(acces, lectureAgents);
    }

    /** Les droits sont inchangés : la session passe à la version courante sans être fermée. */
    void versionSecuriteVue(long version) {
        this.versionSecurite = version;
    }

    boolean estFermee() {
        return fermee.get();
    }

    /** Une trame est arrivée du client (texte ou Pong) : la session est vivante. */
    void signeDeVie() {
        dernierSigneNanos = System.nanoTime();
    }

    /** Vrai si aucun signe de vie depuis plus de {@code delaiNanos}. */
    boolean estMuette(long delaiNanos) {
        return System.nanoTime() - dernierSigneNanos > delaiNanos;
    }

    /** Vrai si le jeton de la session est arrivé à échéance. */
    boolean estExpiree(Instant maintenant) {
        return echeance != null && !maintenant.isBefore(echeance);
    }
}
