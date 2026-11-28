package com.homelab.app;

import com.homelab.app.agent.protocole.CodecMessages;
import com.homelab.app.agent.protocole.MessageAgent;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Faux agent d'exécution des tests : vrai client WebSocket ({@link StandardWebSocketClient}) qui se connecte avec un
 * jeton ({@code Authorization: Bearer}), envoie n'importe quel {@link MessageAgent} (ou un texte brut) et range les
 * messages reçus du serveur dans une file. Il n'envoie RIEN de lui-même (ni BONJOUR, ni battement) : chaque test
 * décide de ce qui part et quand, ce qui rend les scénarios déterministes.
 *
 * <p>{@link #attendre} retire de la file le premier message du type demandé et laisse les autres en place (un test
 * peut attendre un {@code ACQUITTE} sans perdre un {@code LANCER} arrivé avant). Un message reçu illisible fait
 * échouer l'attente suivante.
 */
public final class FauxAgent implements AutoCloseable {

    /** Route de connexion (préfixe {@code /api/v1}). */
    public static final String CHEMIN = "/api/v1/agents/connexion";
    /** Route de connexion (préfixe court). */
    public static final String CHEMIN_COURT = "/api/v1/agents/connexion";

    private final Object verrou = new Object();
    private final Object envoi = new Object();
    private final LinkedList<MessageAgent> recus = new LinkedList<>();
    private final List<String> illisibles = new ArrayList<>();
    private final CountDownLatch ferme = new CountDownLatch(1);
    private volatile CloseStatus fermeture;
    private volatile WebSocketSession session;

    private FauxAgent() {
    }

    /** URL de connexion sur le serveur de test. */
    public static String url(int port) {
        return "ws://localhost:" + port + CHEMIN;
    }

    /** Connexion à {@code ws://localhost:<port>/api/v1/agents/connexion} ; lève une exception si elle est refusée. */
    public static FauxAgent connecter(int port, String jeton) throws Exception {
        return connecter(url(port), jeton);
    }

    /** Connexion à l'URL donnée ; lève une exception si la poignée de main est refusée. */
    public static FauxAgent connecter(String url, String jeton) throws Exception {
        FauxAgent agent = new FauxAgent();
        WebSocketHttpHeaders entetes = new WebSocketHttpHeaders();
        if (jeton != null) {
            entetes.set("Authorization", "Bearer " + jeton);
        }
        agent.session = new StandardWebSocketClient()
                .execute(agent.new Reception(), entetes, URI.create(url))
                .get(10, TimeUnit.SECONDS);
        return agent;
    }

    /**
     * Tente une connexion (client JDK, qui expose le statut HTTP d'un refus) : {@code -1} si elle aboutit (elle est
     * alors refermée), sinon le statut HTTP qui a refusé la poignée de main (0 si l'échec n'est pas une réponse HTTP).
     * {@code jeton} nul : aucun en-tête {@code Authorization}.
     */
    public static int refus(String url, String jeton) throws Exception {
        WebSocket.Builder constructeur = HttpClient.newHttpClient().newWebSocketBuilder();
        if (jeton != null) {
            constructeur.header("Authorization", "Bearer " + jeton);
        }
        try {
            WebSocket ws = constructeur.buildAsync(URI.create(url), new WebSocket.Listener() { })
                    .get(10, TimeUnit.SECONDS);
            ws.abort();
            return -1;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException refus) {
                return refus.getResponse().statusCode();
            }
            return 0;
        }
    }

    /** BONJOUR ordinaire (protocole 1, rien en cours, aucun résultat à rejouer). */
    public static MessageAgent.Bonjour bonjour(String nom, String version) {
        return bonjour(nom, version, 1);
    }

    /** BONJOUR ordinaire avec le protocole donné. */
    public static MessageAgent.Bonjour bonjour(String nom, String version, int protocole) {
        return new MessageAgent.Bonjour(nom, version, protocole, "21.0.5", "Linux 6.1", "hote-" + nom,
                Instant.now(), List.of(), List.of());
    }

    /** BONJOUR ordinaire annonçant l'instance (installation) donnée. */
    public static MessageAgent.Bonjour bonjour(String nom, String version, String instance) {
        return new MessageAgent.Bonjour(nom, version, 1, "21.0.5", "Linux 6.1", "hote-" + nom,
                Instant.now(), List.of(), List.of(), List.of(), instance);
    }

    /** Envoie {@link #bonjour(String, String, String)} et rend le {@code BIENVENUE}. */
    public MessageAgent.Bienvenue direBonjour(String nom, String version, String instance) throws Exception {
        envoyer(bonjour(nom, version, instance));
        return attendre(MessageAgent.Bienvenue.class, Duration.ofSeconds(10));
    }

    /** Envoie {@link #bonjour(String, String)} et rend le {@code BIENVENUE} (échec du test s'il n'arrive pas). */
    public MessageAgent.Bienvenue direBonjour(String nom, String version) throws Exception {
        envoyer(bonjour(nom, version));
        return attendre(MessageAgent.Bienvenue.class, Duration.ofSeconds(10));
    }

    /** Envoie un message du protocole. */
    public void envoyer(MessageAgent message) throws Exception {
        envoyerBrut(CodecMessages.ecrire(message));
    }

    /** Envoie un texte quelconque (message invalide, champ manquant…). */
    public void envoyerBrut(String texte) throws Exception {
        synchronized (envoi) { // l'envoi d'une session WebSocket n'est pas sûr entre fils
            session.sendMessage(new TextMessage(texte));
        }
    }

    /** Envoie un BATTEMENT ({@code ts} = maintenant). */
    public void battre(int runsEnCours) throws Exception {
        envoyer(new MessageAgent.Battement(Instant.now(), runsEnCours));
    }

    /**
     * Premier message reçu du type demandé, retiré de la file (les autres restent) ; attend au plus {@code delai}.
     *
     * @throws AssertionError rien de ce type dans le délai, ou un message reçu était illisible
     */
    public <T extends MessageAgent> T attendre(Class<T> type, Duration delai) throws InterruptedException {
        long fin = System.nanoTime() + delai.toNanos();
        synchronized (verrou) {
            while (true) {
                if (!illisibles.isEmpty()) {
                    throw new AssertionError("Message illisible reçu du serveur : " + illisibles);
                }
                for (Iterator<MessageAgent> it = recus.iterator(); it.hasNext(); ) {
                    MessageAgent m = it.next();
                    if (type.isInstance(m)) {
                        it.remove();
                        return type.cast(m);
                    }
                }
                long reste = fin - System.nanoTime();
                if (reste <= 0) {
                    throw new AssertionError("Aucun " + type.getSimpleName() + " reçu en " + delai
                            + " (reçus : " + recus + ", fermeture : " + fermeture + ")");
                }
                TimeUnit.NANOSECONDS.timedWait(verrou, reste);
            }
        }
    }

    /** Messages reçus et pas encore consommés par {@link #attendre}, sans attendre. */
    public List<MessageAgent> recus() {
        synchronized (verrou) {
            return List.copyOf(recus);
        }
    }

    /** Vrai si la connexion s'est fermée (d'un côté ou de l'autre) dans le délai. */
    public boolean attendreFermeture(Duration delai) throws InterruptedException {
        return ferme.await(delai.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Statut de fermeture ({@code null} tant que la connexion est ouverte). */
    public CloseStatus fermeture() {
        return fermeture;
    }

    public boolean estOuvert() {
        return session.isOpen();
    }

    /** Fermeture normale côté agent (idempotente). */
    @Override
    public void close() {
        try {
            if (session.isOpen()) {
                session.close(CloseStatus.NORMAL);
            }
        } catch (Exception ignore) {
            // déjà fermée
        }
    }

    /** Réception : chaque texte est lu par le codec du protocole et rangé dans la file. */
    private final class Reception extends TextWebSocketHandler {

        @Override
        protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
            synchronized (verrou) {
                try {
                    recus.add(CodecMessages.lire(message.getPayload()));
                } catch (CodecMessages.MessageInvalide e) {
                    illisibles.add(e.getMessage());
                }
                verrou.notifyAll();
            }
        }

        @Override
        public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
            fermeture = status;
            ferme.countDown();
            synchronized (verrou) {
                verrou.notifyAll();
            }
        }
    }
}
