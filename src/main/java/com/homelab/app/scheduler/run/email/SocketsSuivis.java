package com.homelab.app.scheduler.run.email;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sockets d'un envoi SMTP, suivis pour pouvoir les fermer depuis un autre thread (abort, délai global du run).
 *
 * <p>{@code Transport.close()} de JavaMail est {@code synchronized} comme {@code sendMessage} : il attend la fin de
 * l'envoi qu'on veut justement interrompre. Fermer le socket, lui, fait échouer la lecture ou l'écriture bloquée
 * et libère le thread. Un socket créé APRÈS {@link #fermerTout()} est fermé aussitôt (abort pendant la connexion).
 *
 * <p>Limite : en TLS implicite, JavaMail crée lui-même le socket TCP avant de le confier à la fabrique TLS ; la
 * phase de connexion TCP n'est donc suivie qu'une fois établie (elle reste bornée par le délai de connexion).
 */
public final class SocketsSuivis {

    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean ferme;

    /** Ferme tous les sockets suivis, et ceux qui seront créés ensuite. N'échoue jamais. */
    public void fermerTout() {
        ferme = true;
        for (Socket s : sockets) {
            fermer(s);
        }
    }

    private <S extends Socket> S suivre(S socket) {
        sockets.add(socket);
        if (ferme) {
            fermer(socket);
        }
        return socket;
    }

    private static void fermer(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // déjà fermé ou en erreur : sans importance
        }
    }

    /** Fabrique des sockets en clair (propriété {@code mail.smtp.socketFactory}). */
    public SocketFactory fabriqueClaire() {
        return new SocketFactory() {
            @Override
            public Socket createSocket() {
                return suivre(new Socket());
            }

            @Override
            public Socket createSocket(String hote, int port) throws IOException {
                return suivre(new Socket(hote, port));
            }

            @Override
            public Socket createSocket(String hote, int port, InetAddress adresseLocale, int portLocal)
                    throws IOException {
                return suivre(new Socket(hote, port, adresseLocale, portLocal));
            }

            @Override
            public Socket createSocket(InetAddress hote, int port) throws IOException {
                return suivre(new Socket(hote, port));
            }

            @Override
            public Socket createSocket(InetAddress hote, int port, InetAddress adresseLocale, int portLocal)
                    throws IOException {
                return suivre(new Socket(hote, port, adresseLocale, portLocal));
            }
        };
    }

    /** Fabrique TLS (propriété {@code mail.smtp.ssl.socketFactory}) : délègue à {@code delegue} et suit les sockets. */
    public SSLSocketFactory fabriqueTls(SSLSocketFactory delegue) {
        return new SSLSocketFactory() {
            @Override
            public String[] getDefaultCipherSuites() {
                return delegue.getDefaultCipherSuites();
            }

            @Override
            public String[] getSupportedCipherSuites() {
                return delegue.getSupportedCipherSuites();
            }

            @Override
            public Socket createSocket(Socket socket, String hote, int port, boolean fermerAvecLaCouche)
                    throws IOException {
                suivre(socket); // le socket TCP sous-jacent (STARTTLS : celui de la session en clair)
                return suivre(delegue.createSocket(socket, hote, port, fermerAvecLaCouche));
            }

            @Override
            public Socket createSocket() throws IOException {
                return suivre(delegue.createSocket());
            }

            @Override
            public Socket createSocket(String hote, int port) throws IOException {
                return suivre(delegue.createSocket(hote, port));
            }

            @Override
            public Socket createSocket(String hote, int port, InetAddress adresseLocale, int portLocal)
                    throws IOException {
                return suivre(delegue.createSocket(hote, port, adresseLocale, portLocal));
            }

            @Override
            public Socket createSocket(InetAddress hote, int port) throws IOException {
                return suivre(delegue.createSocket(hote, port));
            }

            @Override
            public Socket createSocket(InetAddress hote, int port, InetAddress adresseLocale, int portLocal)
                    throws IOException {
                return suivre(delegue.createSocket(hote, port, adresseLocale, portLocal));
            }
        };
    }
}
