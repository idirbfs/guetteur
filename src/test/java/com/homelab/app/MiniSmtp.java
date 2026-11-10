package com.homelab.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Serveur SMTP minimal et programmable (clair, sans TLS ni authentification) pour les cas que GreenMail ne sait
 * pas simuler : destinataire refusé, absence de réponse après le corps, connexion coupée au QUIT, réponse lente.
 */
final class MiniSmtp implements AutoCloseable {

    /** Destinataires refusés (550) : le test fournit un prédicat sur l'adresse. */
    volatile Predicate<String> refuseDestinataire = adresse -> false;
    /** Faux : le corps est lu en entier mais la réponse finale du DATA n'est jamais envoyée. */
    volatile boolean repondreApresData = true;
    /** Vrai : la connexion est coupée à la réception de QUIT, sans réponse. */
    volatile boolean coupeAuQuit = false;
    /** Vrai : le serveur accepte la connexion et ne dit RIEN (pas même la bannière). */
    volatile boolean muet = false;
    /** Strictement positif : la bannière est envoyée caractère par caractère, avec cette pause (ms) entre deux. */
    volatile int banniereLenteMs = 0;

    /** Corps (DATA) intégralement reçus. */
    final List<String> messages = new CopyOnWriteArrayList<>();
    /** Adresses de RCPT TO acceptées, dans l'ordre. */
    final List<String> destinatairesAcceptes = new CopyOnWriteArrayList<>();
    final AtomicInteger commandesData = new AtomicInteger();
    private final ServerSocket serveur;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();

    MiniSmtp() throws IOException {
        serveur = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::accepter, "mini-smtp");
        t.setDaemon(true);
        t.start();
    }

    int port() {
        return serveur.getLocalPort();
    }

    private void accepter() {
        while (!serveur.isClosed()) {
            try {
                Socket s = serveur.accept();
                sockets.add(s);
                Thread t = new Thread(() -> servir(s), "mini-smtp-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void servir(Socket s) {
        try (s) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = s.getOutputStream();
            if (muet) {
                Thread.sleep(60_000);
                return;
            }
            if (banniereLenteMs > 0) {
                for (char c : "220 lent ESMTP pret\r\n".toCharArray()) {
                    out.write(c);
                    out.flush();
                    Thread.sleep(banniereLenteMs);
                }
            } else {
                envoyer(out, "220 mini ESMTP");
            }
            String ligne;
            while ((ligne = in.readLine()) != null) {
                String commande = ligne.toUpperCase(java.util.Locale.ROOT);
                if (commande.startsWith("EHLO") || commande.startsWith("HELO")) {
                    envoyer(out, "250-mini");
                    envoyer(out, "250 8BITMIME");
                } else if (commande.startsWith("MAIL FROM") || commande.startsWith("RSET")) {
                    envoyer(out, "250 2.1.0 OK");
                } else if (commande.startsWith("RCPT TO")) {
                    String adresse = ligne.substring(ligne.indexOf('<') + 1, ligne.indexOf('>'));
                    if (refuseDestinataire.test(adresse)) {
                        envoyer(out, "550 5.1.1 <" + adresse + "> : destinataire refusé");
                    } else {
                        destinatairesAcceptes.add(adresse);
                        envoyer(out, "250 2.1.5 OK");
                    }
                } else if (commande.startsWith("DATA")) {
                    commandesData.incrementAndGet();
                    envoyer(out, "354 go ahead");
                    StringBuilder corps = new StringBuilder();
                    while ((ligne = in.readLine()) != null && !ligne.equals(".")) {
                        corps.append(ligne).append('\n');
                    }
                    messages.add(corps.toString());
                    if (repondreApresData) {
                        envoyer(out, "250 2.0.0 Ok: queued as MINI" + messages.size());
                    } else {
                        Thread.sleep(60_000);
                        return;
                    }
                } else if (commande.startsWith("QUIT")) {
                    if (!coupeAuQuit) {
                        envoyer(out, "221 2.0.0 bye");
                    }
                    return;
                } else {
                    envoyer(out, "502 5.5.2 commande non reconnue");
                }
            }
        } catch (IOException | InterruptedException e) {
            // connexion fermée par le client : normal
        }
    }

    private static void envoyer(OutputStream out, String ligne) throws IOException {
        out.write((ligne + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        try {
            serveur.close();
        } catch (IOException e) {
            // sans importance
        }
        for (Socket s : sockets) {
            try {
                s.close();
            } catch (IOException e) {
                // sans importance
            }
        }
    }
}
