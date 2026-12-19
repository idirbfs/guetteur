package com.homelab.guetteur.distant;

import com.homelab.guetteur.execution.Distant;
import com.homelab.guetteur.execution.ResultatControle;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Les workers se connectent ici et reçoivent les contrôles de leur zone. Un contrôle sans réponse (worker perdu,
 * échéance dépassée, zone vide) rend {@code null} : aucun résultat n'est inventé.
 */
public class ServeurWorkers implements Distant, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServeurWorkers.class);

    /**
     * Bornes des liaisons : silence toléré d'un worker, durée de la présentation (nom et jeton), places au plus retenues
     * par worker, marge ajoutée au délai d'un contrôle avant de le déclarer sans réponse, présentations simultanées.
     */
    public record Bornes(Duration silenceMax, Duration presentation, int placesMax, Duration marge,
            int presentationsSimultanees) {
        public static final Bornes DEFAUT = new Bornes(Duration.ofSeconds(20), Duration.ofSeconds(5), 2_000,
                Duration.ofSeconds(10), 64);
    }

    private record Travail(long id, List<String> arguments, CompletableFuture<ResultatControle> attente) {
    }

    private static final class Liaison {
        final Socket socket;
        final String nom;
        final String zone;
        final int places;
        final Map<Long, Travail> enVol = new HashMap<>();
        final Map<Long, ScheduledFuture<?>> echeances = new HashMap<>();
        final LinkedBlockingQueue<Message> envois = new LinkedBlockingQueue<>();

        Liaison(Socket socket, String nom, String zone, int places) {
            this.socket = socket;
            this.nom = nom;
            this.zone = zone;
            this.places = places;
        }
    }

    private final ServerSocket serveur;
    private final Map<String, Jeton> jetons;
    private final Duration delai;
    // tout l'état de répartition est protégé par le verrou de l'instance
    private final Map<String, List<Liaison>> liaisons = new HashMap<>();
    private final Map<String, ArrayDeque<Travail>> attentes = new HashMap<>();
    private final ScheduledExecutorService echeancier;
    private final Semaphore presentations;
    private final Bornes bornes;
    private long dernierId;

    /** {@code tls} nul : permis sur la boucle locale seulement, les commandes pouvant porter des secrets. */
    public ServeurWorkers(InetSocketAddress adresse, SSLContext tls, List<Jeton> jetons, Duration delai)
            throws IOException {
        this(adresse, tls, jetons, delai, Bornes.DEFAUT);
    }

    public ServeurWorkers(InetSocketAddress adresse, SSLContext tls, List<Jeton> jetons, Duration delai, Bornes bornes)
            throws IOException {
        this.bornes = bornes;
        this.presentations = new Semaphore(bornes.presentationsSimultanees());
        if (tls == null && !adresse.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("workers sur " + adresse + " : TLS obligatoire hors de la boucle locale");
        }
        this.jetons = jetons.stream().collect(Collectors.toMap(Jeton::nom, Function.identity()));
        this.delai = delai;
        if (tls == null) {
            this.serveur = new ServerSocket();
        } else {
            var chiffre = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
            chiffre.setEnabledProtocols(new String[] {"TLSv1.3"});
            this.serveur = chiffre;
        }
        serveur.bind(adresse);
        var pool = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("echeances-workers").factory());
        pool.setRemoveOnCancelPolicy(true);
        this.echeancier = pool;
        Thread.ofPlatform().daemon().name("accueil-workers").start(this::accueillir);
        LOG.info("Workers attendus sur {} ({} déclaré(s), {})", serveur.getLocalSocketAddress(), jetons.size(),
                tls == null ? "sans TLS, boucle locale" : "TLS");
    }

    public int port() {
        return serveur.getLocalPort();
    }

    public synchronized int workers(String zone) {
        return liaisons.getOrDefault(zone, List.of()).size();
    }

    @Override
    public synchronized CompletableFuture<ResultatControle> soumettre(String zone, List<String> arguments) {
        if (workers(zone) == 0) {
            return CompletableFuture.completedFuture(null);
        }
        var travail = new Travail(++dernierId, arguments, new CompletableFuture<>());
        attentes.computeIfAbsent(zone, z -> new ArrayDeque<>()).add(travail);
        repartir(zone);
        return travail.attente();
    }

    /** Donne les contrôles en attente au worker le plus libre. */
    private synchronized void repartir(String zone) {
        var attente = attentes.get(zone);
        while (attente != null && !attente.isEmpty()) {
            Liaison libre = null;
            for (var l : liaisons.getOrDefault(zone, List.of())) {
                if (l.enVol.size() < l.places
                        && (libre == null || l.places - l.enVol.size() > libre.places - libre.enVol.size())) {
                    libre = l;
                }
            }
            if (libre == null) {
                return;
            }
            var travail = attente.poll();
            var choisie = libre;
            choisie.enVol.put(travail.id(), travail);
            choisie.echeances.put(travail.id(), echeancier.schedule(() -> conclure(choisie, travail.id(), null),
                    delai.plus(bornes.marge()).toMillis(), TimeUnit.MILLISECONDS));
            choisie.envois.add(Message.controle(travail.id(), travail.arguments()));
        }
    }

    private void conclure(Liaison liaison, long id, ResultatControle resultat) {
        Travail travail;
        synchronized (this) {
            travail = liaison.enVol.remove(id);
            var echeance = liaison.echeances.remove(id);
            if (echeance != null) {
                echeance.cancel(false);
            }
            repartir(liaison.zone);
        }
        // un identifiant inconnu est une réponse arrivée après l'échéance : ignorée
        if (travail != null) {
            travail.attente().complete(resultat);
        }
    }

    private void accueillir() {
        while (!serveur.isClosed()) {
            try {
                Socket socket = serveur.accept();
                if (!presentations.tryAcquire()) {
                    socket.close();
                    continue;
                }
                Thread.ofVirtual().name("worker").start(() -> servir(socket));
            } catch (IOException e) {
                if (!serveur.isClosed()) {
                    LOG.warn("Connexion de worker refusée", e);
                }
            }
        }
    }

    private void servir(Socket socket) {
        Liaison liaison = null;
        boolean enPresentation = true;
        // sur toute la présentation : un délai par lecture se contourne en envoyant un octet de temps en temps
        var coupure = echeancier.schedule(() -> fermer(socket), bornes.presentation().toMillis(), TimeUnit.MILLISECONDS);
        try (socket) {
            socket.setSoTimeout((int) bornes.presentation().toMillis());
            var entree = new BufferedInputStream(socket.getInputStream());
            var sortie = socket.getOutputStream();
            var bonjour = Message.lire(entree);
            var jeton = bonjour == null || bonjour.nom() == null ? null : jetons.get(bonjour.nom());
            if (jeton == null || bonjour.jeton() == null || !jeton.accepte(bonjour.jeton())
                    || bonjour.places() == null || bonjour.places() < 1) {
                LOG.warn("Worker refusé depuis {}", socket.getRemoteSocketAddress());
                return;
            }
            coupure.cancel(false);
            presentations.release();
            enPresentation = false;
            socket.setSoTimeout((int) bornes.silenceMax().toMillis());
            Message.bienvenue(delai.toMillis()).ecrire(sortie);
            liaison = new Liaison(socket, jeton.nom(), jeton.zone(), Math.min(bonjour.places(), bornes.placesMax()));
            var active = liaison;
            Thread ecrivain = Thread.ofVirtual().name("envoi-" + jeton.nom()).start(() -> envoyer(active, sortie));
            synchronized (this) {
                liaisons.computeIfAbsent(active.zone, z -> new ArrayList<>()).add(active);
            }
            LOG.info("Worker {} connecté (zone {}, {} places)", active.nom, active.zone, active.places);
            try {
                for (var message = Message.lire(entree); message != null; message = Message.lire(entree)) {
                    if ("resultat".equals(message.type()) && message.id() != null && message.resultat() != null) {
                        conclure(active, message.id(), borner(message.resultat()));
                    } else if ("vivant".equals(message.type())) {
                        active.envois.add(Message.vivant());
                    }
                }
            } finally {
                ecrivain.interrupt();
            }
        } catch (IOException e) {
            LOG.debug("Liaison avec un worker rompue", e);
        } finally {
            coupure.cancel(false);
            if (enPresentation) {
                presentations.release();
            }
            if (liaison != null) {
                retirer(liaison);
            }
        }
    }

    private static ResultatControle borner(ResultatControle r) {
        int code = r.code() >= 0 && r.code() <= 3 ? r.code() : 3;
        return new ResultatControle(code, texte(r.sortie()), texte(r.mesures()), texte(r.suite()),
                Math.max(0, r.dureeMs()));
    }

    private static String texte(String valeur) {
        return valeur == null ? "" : valeur;
    }

    private void envoyer(Liaison liaison, java.io.OutputStream sortie) {
        try {
            while (true) {
                liaison.envois.take().ecrire(sortie);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            fermer(liaison.socket);
        }
    }

    private static void fermer(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignoree) {
            LOG.debug("Fermeture", ignoree);
        }
    }

    private void retirer(Liaison liaison) {
        var perdus = new ArrayList<Travail>();
        synchronized (this) {
            var zone = liaisons.get(liaison.zone);
            if (zone != null) {
                zone.remove(liaison);
            }
            liaison.echeances.values().forEach(e -> e.cancel(false));
            perdus.addAll(liaison.enVol.values());
            liaison.enVol.clear();
            if (zone == null || zone.isEmpty()) {
                var attente = attentes.remove(liaison.zone);
                if (attente != null) {
                    perdus.addAll(attente);
                }
            }
        }
        LOG.warn("Worker {} déconnecté (zone {}), {} contrôle(s) sans réponse", liaison.nom, liaison.zone,
                perdus.size());
        perdus.forEach(t -> t.attente().complete(null));
    }

    @Override
    public void close() throws IOException {
        serveur.close();
        List<Liaison> toutes;
        synchronized (this) {
            toutes = liaisons.values().stream().flatMap(List::stream).toList();
        }
        for (var liaison : toutes) {
            liaison.socket.close();
        }
        echeancier.shutdownNow();
    }
}
