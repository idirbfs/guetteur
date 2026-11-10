package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Client WebSocket réel des tests (JDK {@code java.net.http.WebSocket}) : range les trames texte reçues dans une file
 * et mémorise la fermeture. Répond seul aux Ping du serveur (comportement du JDK, comme un navigateur).
 */
public final class ClientWs implements WebSocket.Listener {

    private static final ObjectMapper JSON = new ObjectMapper();

    public final BlockingQueue<String> recus = new LinkedBlockingQueue<>();
    /** Nombre de Ping WebSocket reçus du serveur (le JDK répond Pong seul). */
    public final java.util.concurrent.atomic.AtomicInteger pings = new java.util.concurrent.atomic.AtomicInteger();
    private final StringBuilder tampon = new StringBuilder();
    private final CountDownLatch ferme = new CountDownLatch(1);
    private volatile int codeFermeture = -1;
    private volatile String motifFermeture;
    private volatile WebSocket ws;

    /** Connexion ; lève une exception si la poignée de main est refusée. */
    public static ClientWs connecter(String url) throws Exception {
        ClientWs client = new ClientWs();
        client.ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create(url), client).get(10, TimeUnit.SECONDS);
        return client;
    }

    /**
     * Tente la connexion : {@code null} si elle aboutit (la session est alors refermée), sinon le code HTTP de la
     * réponse qui a refusé la poignée de main (0 si l'échec n'est pas une réponse HTTP).
     */
    public static Integer refus(String url) throws Exception {
        try {
            ClientWs c = connecter(url);
            c.fermer();
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof java.net.http.WebSocketHandshakeException refus) {
                return refus.getResponse().statusCode();
            }
            return 0;
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        tampon.append(data);
        if (last) {
            recus.add(tampon.toString());
            tampon.setLength(0);
        }
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket webSocket, java.nio.ByteBuffer message) {
        pings.incrementAndGet();
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        codeFermeture = statusCode;
        motifFermeture = reason;
        ferme.countDown();
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        if (codeFermeture < 0) {
            codeFermeture = 1006;
            motifFermeture = String.valueOf(error);
        }
        ferme.countDown();
    }

    public void envoyer(String json) throws Exception {
        ws.sendText(json, true).get(5, TimeUnit.SECONDS);
    }

    /** Prochaine trame JSON, ou {@code null} si rien n'arrive dans le délai. */
    public JsonNode suivante(long delaiMs) throws Exception {
        String brut = recus.poll(delaiMs, TimeUnit.MILLISECONDS);
        return brut == null ? null : JSON.readTree(brut);
    }

    /** Lit jusqu'à une trame vérifiant le filtre (les autres sont jetées) ; {@code null} au bout du délai. */
    public JsonNode attendre(Predicate<JsonNode> filtre, long delaiMs) throws Exception {
        long fin = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delaiMs);
        while (true) {
            long reste = TimeUnit.NANOSECONDS.toMillis(fin - System.nanoTime());
            if (reste <= 0) {
                return null;
            }
            JsonNode trame = suivante(reste);
            if (trame == null) {
                return null;
            }
            if (filtre.test(trame)) {
                return trame;
            }
        }
    }

    /** Toutes les trames déjà reçues (sans attendre). */
    public List<JsonNode> videLaFile() throws Exception {
        List<JsonNode> tout = new ArrayList<>();
        String brut;
        while ((brut = recus.poll()) != null) {
            tout.add(JSON.readTree(brut));
        }
        return tout;
    }

    public boolean attendreFermeture(long delaiMs) throws InterruptedException {
        return ferme.await(delaiMs, TimeUnit.MILLISECONDS);
    }

    public int codeFermeture() {
        return codeFermeture;
    }

    public String motifFermeture() {
        return motifFermeture;
    }

    public void fermer() {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "fin").get(2, TimeUnit.SECONDS);
        } catch (Exception ignore) {
            // déjà fermé
        }
    }

    /** Coupe la connexion sans poignée de fermeture (client qui disparaît). */
    public void abandonner() {
        ws.abort();
    }

    public CompletableFuture<WebSocket> socket() {
        return CompletableFuture.completedFuture(ws);
    }
}
