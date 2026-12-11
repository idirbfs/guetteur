package com.homelab.guetteur.execution;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Démon NRPE minimal pour les tests : en clair ou en TLS anonyme (ADH), une réponse programmée. */
final class FauxDemonNrpe implements AutoCloseable {

    enum Comportement { REPOND, SE_TAIT, COUPE_EN_COURS }

    private final ServerSocket serveur;
    private final Thread fil;
    final List<String> recues = new CopyOnWriteArrayList<>();
    volatile int code = 0;
    volatile String texte = "OK";
    volatile Comportement comportement = Comportement.REPOND;
    /** Attente avant de répondre : garde les connexions ouvertes ensemble. */
    volatile long delaiReponseMs = 0;
    private final AtomicInteger ouvertes = new AtomicInteger();
    private final AtomicInteger maximum = new AtomicInteger();

    FauxDemonNrpe(boolean tls) throws Exception {
        if (tls) {
            ClientNrpe.autoriserTlsAnonyme();
            var ctx = SSLContext.getInstance("TLS");
            ctx.init(null, null, null);
            var s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getLoopbackAddress());
            s.setEnabledCipherSuites(java.util.Arrays.stream(s.getSupportedCipherSuites())
                    .filter(x -> x.contains("_anon_")).toArray(String[]::new));
            serveur = s;
        } else {
            serveur = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        }
        fil = Thread.ofVirtual().name("faux-nrpe").start(this::servir);
    }

    /** Plus grand nombre de connexions traitées en même temps. */
    int maximumSimultane() {
        return maximum.get();
    }

    int port() {
        return serveur.getLocalPort();
    }

    private void servir() {
        while (!serveur.isClosed()) {
            try {
                Socket s = serveur.accept();
                Thread.ofVirtual().start(() -> {
                    try (s) {
                        s.setSoTimeout(5000);
                        int n = ouvertes.incrementAndGet();
                        maximum.accumulateAndGet(n, Math::max);
                        try {
                            traiter(s);
                        } finally {
                            ouvertes.decrementAndGet();
                        }
                    } catch (IOException e) {
                        // client parti : sans importance pour les tests
                    }
                });
            } catch (IOException e) {
                // fermeture du serveur
            }
        }
    }

    private void traiter(Socket s) throws IOException {
        InputStream entree = s.getInputStream();
        byte[] requete = entree.readNBytes(PaquetNrpe.TAILLE);
        if (requete.length != PaquetNrpe.TAILLE) {
            return;
        }
        int fin = 10;
        while (requete[fin] != 0) {
            fin++;
        }
        recues.add(new String(requete, 10, fin - 10, StandardCharsets.UTF_8));
        OutputStream sortie = s.getOutputStream();
        switch (comportement) {
            case SE_TAIT -> {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            case COUPE_EN_COURS -> {
                sortie.write(new byte[100]);
                sortie.flush();
            }
            case REPOND -> {
                if (delaiReponseMs > 0) {
                    try {
                        Thread.sleep(delaiReponseMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                var b = ByteBuffer.allocate(PaquetNrpe.TAILLE);
                b.putShort((short) 2).putShort((short) 2).putInt(0).putShort((short) code);
                b.put(texte.getBytes(StandardCharsets.UTF_8));
                var crc = new CRC32();
                crc.update(b.array());
                b.putInt(4, (int) crc.getValue());
                sortie.write(b.array());
                sortie.flush();
            }
        }
    }

    @Override
    public void close() throws IOException {
        serveur.close();
        fil.interrupt();
    }
}
