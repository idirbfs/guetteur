package com.homelab.guetteur.distant;

import com.homelab.guetteur.execution.Executant;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Programme déporté : ouvre lui-même la connexion vers le serveur, exécute les plugins de ses propres répertoires
 * et rend les résultats. Il essaie les adresses à tour de rôle : le serveur actif et celui de secours.
 */
public class Worker implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Worker.class);
    private static final int CONNEXION_MS = 5_000;
    private static final int SILENCE_MAX_MS = 20_000;
    private static final int BATTEMENT_S = 5;

    private final List<InetSocketAddress> serveurs;
    private final SSLContext tls;
    private final String nom;
    private final String jeton;
    private final int places;
    private final List<Path> plugins;
    private final Semaphore libres;
    private volatile boolean arrete;
    private volatile Socket courante;
    private Executant executant;
    private long delaiMs;

    public Worker(List<InetSocketAddress> serveurs, SSLContext tls, String nom, String jeton, int places,
            List<Path> plugins) {
        if (tls == null && serveurs.stream()
                .anyMatch(s -> s.getAddress() == null || !s.getAddress().isLoopbackAddress())) {
            throw new IllegalArgumentException("TLS obligatoire hors de la boucle locale : indiquer --ca");
        }
        this.serveurs = serveurs;
        this.tls = tls;
        this.nom = nom;
        this.jeton = jeton;
        this.places = places;
        this.plugins = plugins;
        this.libres = new Semaphore(places);
    }

    /** Ne rend la main qu'après {@link #close()}. */
    public void tourner() {
        int pause = 1;
        for (int essai = 0; !arrete; essai++) {
            var serveur = serveurs.get(essai % serveurs.size());
            try {
                if (servir(serveur)) {
                    pause = 1;
                }
            } catch (IOException e) {
                LOG.debug("Serveur {} injoignable", serveur, e);
            }
            if (arrete) {
                return;
            }
            try {
                // chaque adresse est essayée avant d'allonger l'attente
                TimeUnit.SECONDS.sleep(pause);
                if (essai % serveurs.size() == serveurs.size() - 1) {
                    pause = Math.min(10, pause * 2);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Vrai si le serveur a accepté la connexion. */
    private boolean servir(InetSocketAddress serveur) throws IOException {
        try (Socket socket = ouvrir(serveur)) {
            courante = socket;
            var entree = new BufferedInputStream(socket.getInputStream());
            var sortie = socket.getOutputStream();
            Message.bonjour(nom, jeton, places).ecrire(sortie);
            if (!accueilli(Message.lire(entree), serveur)) {
                return false;
            }
            var lanceur = executant;
            LOG.info("Connecté à {}", serveur);
            ScheduledExecutorService battement = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("battement").factory());
            battement.scheduleAtFixedRate(() -> ecrire(Message.vivant(), sortie, socket), BATTEMENT_S, BATTEMENT_S,
                    TimeUnit.SECONDS);
            var fils = Executors.newVirtualThreadPerTaskExecutor();
            try {
                for (var message = Message.lire(entree); message != null; message = Message.lire(entree)) {
                    if (estUnControle(message)) {
                        var controle = message;
                        fils.submit(() -> executer(lanceur, controle, sortie, socket));
                    }
                }
            } finally {
                // sans attendre : les contrôles de cette liaison n'ont plus de destinataire
                fils.shutdownNow();
                battement.shutdownNow();
                LOG.info("Déconnecté de {}", serveur);
            }
            return true;
        }
    }

    /** Le serveur a-t-il accepté ce worker ? Prend alors son délai de contrôle et prépare l'exécutant. */
    private boolean accueilli(Message bienvenue, InetSocketAddress serveur) {
        if (bienvenue == null || !"bienvenue".equals(bienvenue.type()) || bienvenue.delaiMs() == null) {
            LOG.warn("Refusé par {} : vérifier le nom et le jeton", serveur);
            return false;
        }
        if (executant == null || delaiMs != bienvenue.delaiMs()) {
            delaiMs = bienvenue.delaiMs();
            executant = new Executant(plugins, Duration.ofMillis(delaiMs));
        }
        return true;
    }

    private static boolean estUnControle(Message message) {
        return "controle".equals(message.type()) && message.id() != null && message.arguments() != null
                && !message.arguments().isEmpty();
    }

    private void executer(Executant lanceur, Message controle, OutputStream sortie, Socket socket) {
        try {
            libres.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            var resultat = lanceur.executer(controle.arguments());
            if (resultat != null) {
                ecrire(Message.resultat(controle.id(), resultat), sortie, socket);
            }
        } finally {
            libres.release();
        }
    }

    private Socket ouvrir(InetSocketAddress serveur) throws IOException {
        var brute = new Socket();
        try {
            brute.connect(serveur, CONNEXION_MS);
            brute.setSoTimeout(SILENCE_MAX_MS);
            if (tls == null) {
                return brute;
            }
            var chiffree = (SSLSocket) tls.getSocketFactory().createSocket(brute, serveur.getHostString(),
                    serveur.getPort(), true);
            var parametres = chiffree.getSSLParameters();
            // sans cela, un certificat valable pour un autre nom serait accepté
            parametres.setEndpointIdentificationAlgorithm("HTTPS");
            chiffree.setSSLParameters(parametres);
            chiffree.startHandshake();
            return chiffree;
        } catch (IOException e) {
            brute.close();
            throw e;
        }
    }

    private static void ecrire(Message message, java.io.OutputStream sortie, Socket socket) {
        try {
            message.ecrire(sortie);
        } catch (IOException e) {
            try {
                socket.close();
            } catch (IOException ignoree) {
                LOG.debug("Fermeture", ignoree);
            }
        }
    }

    @Override
    public void close() throws IOException {
        arrete = true;
        var socket = courante;
        if (socket != null) {
            socket.close();
        }
    }
}
