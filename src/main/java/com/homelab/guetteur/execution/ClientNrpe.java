package com.homelab.guetteur.execution;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.Security;
import java.time.Duration;
import java.util.Arrays;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Client NRPE v2 en Java : remplace le lancement de {@code check_nrpe} (un processus par contrôle) par une connexion TCP.
 * Les sockets bloquants conviennent aux fils virtuels : l'attente ne retient aucun fil de plateforme.
 *
 * <p>Les agents NRPE chiffrent en TLS <em>anonyme</em> (ADH, sans certificat) : le client n'authentifie donc pas
 * l'agent, exactement comme {@code check_nrpe}. Le JDK désactive ces suites ; {@link #autoriserTlsAnonyme()} retire
 * « anon » de {@code jdk.tls.disabledAlgorithms}. Seule une socket qui active ces suites par son code (ce client) peut
 * les négocier : les suites anonymes restent hors des suites activées par défaut.
 */
public final class ClientNrpe {

    private static final String TLS_ANONYME = "_anon_";

    static {
        autoriserTlsAnonyme();
    }

    /** À appeler avant tout autre usage de TLS dans le processus : le JDK lit cette propriété une seule fois. */
    public static synchronized void autoriserTlsAnonyme() {
        String interdits = Security.getProperty("jdk.tls.disabledAlgorithms");
        if (interdits != null && interdits.contains("anon")) {
            Security.setProperty("jdk.tls.disabledAlgorithms",
                    Arrays.stream(interdits.split(",")).map(String::strip).filter(a -> !"anon".equals(a))
                            .collect(java.util.stream.Collectors.joining(", ")));
        }
    }

    PaquetNrpe.Reponse interroger(String hote, int port, String commande, Duration delai, boolean tls)
            throws IOException {
        byte[] requete = PaquetNrpe.requete(commande);
        long fin = System.nanoTime() + delai.toNanos();
        try (Socket brute = new Socket()) {
            try {
                brute.connect(new InetSocketAddress(hote, port), restant(fin));
            } catch (ConnectException e) {
                throw new IOException("connect to address " + hote + " and port " + port + ": Connection refused", e);
            }
            Socket socket = tls ? chiffrer(brute, hote, port, fin, delai) : brute;
            socket.setSoTimeout(restant(fin));
            socket.getOutputStream().write(requete);
            socket.getOutputStream().flush();
            byte[] lu = lire(socket, fin, delai);
            if (lu.length != PaquetNrpe.TAILLE) {
                throw new IOException("CHECK_NRPE: Error receiving data from daemon.");
            }
            return PaquetNrpe.lire(lu);
        } catch (SocketTimeoutException e) {
            var expiree = new SocketTimeoutException("CHECK_NRPE: Socket timeout after " + delai.toSeconds() + " seconds.");
            expiree.initCause(e);
            throw expiree;
        }
    }

    private static Socket chiffrer(Socket brute, String hote, int port, long fin, Duration delai) throws IOException {
        try {
            var contexte = SSLContext.getInstance("TLS");  // NOSONAR S4423 S5527 : NRPE parle en TLS anonyme (ADH) sans certificat, comme check_nrpe ; protection = allowed_hosts de l'agent
            contexte.init(null, null, null);
            var socket = (SSLSocket) contexte.getSocketFactory().createSocket(brute, hote, port, true);
            socket.setEnabledProtocols(new String[] {"TLSv1.2"});
            socket.setEnabledCipherSuites(Arrays.stream(socket.getSupportedCipherSuites())  // NOSONAR S4423 : suites anonymes imposées par le protocole NRPE des agents existants
                    .filter(s -> s.contains(TLS_ANONYME)).toArray(String[]::new));
            socket.setSoTimeout(restant(fin));
            socket.startHandshake();
            return socket;
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("CHECK_NRPE: Error - Could not complete SSL handshake. " + e.getMessage(), e);
        }
    }

    /** Lit jusqu'à un paquet complet ou jusqu'à la fermeture de la connexion. */
    private static byte[] lire(Socket socket, long fin, Duration delai) throws IOException {
        byte[] tampon = new byte[PaquetNrpe.TAILLE];
        int total = 0;
        while (total < tampon.length) {
            socket.setSoTimeout(restant(fin));
            int n = socket.getInputStream().read(tampon, total, tampon.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total == tampon.length ? tampon : Arrays.copyOf(tampon, total);
    }

    /** Millisecondes avant l'échéance ; au moins 1, car 0 signifie « sans limite » pour une socket. */
    private static int restant(long fin) throws SocketTimeoutException {
        long ms = (fin - System.nanoTime()) / 1_000_000;
        if (ms <= 0) {
            throw new SocketTimeoutException();
        }
        return (int) Math.min(ms, Integer.MAX_VALUE);
    }
}
