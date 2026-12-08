package com.homelab.guetteur.livestatus;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Serveur Livestatus : ni authentification ni chiffrement, à ne lier qu'à une adresse réservée à Thruk. */
public class ServeurLivestatus implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServeurLivestatus.class);
    private static final int TAILLE_MAX = 1 << 20;

    private final ServerSocket ecoute;
    private final Donnees donnees;
    private final Duration delaiLecture;

    public ServeurLivestatus(InetSocketAddress adresse, Donnees donnees, Duration delaiLecture) {
        this.donnees = donnees;
        this.delaiLecture = delaiLecture;
        try {
            ecoute = new ServerSocket();
            ecoute.bind(adresse);
        } catch (IOException e) {
            throw new UncheckedIOException("Livestatus : écoute impossible sur " + adresse, e);
        }
        // fil non démon : c'est lui qui garde l'application en vie
        Thread.ofPlatform().name("livestatus-ecoute").daemon(false).start(this::accepter);
    }

    public int port() {
        return ecoute.getLocalPort();
    }

    @Override
    public void close() throws IOException {
        ecoute.close();
    }

    private void accepter() {
        while (!ecoute.isClosed()) {
            try {
                Socket client = ecoute.accept();
                Thread.ofVirtual().name("livestatus-client").start(() -> servir(client));
            } catch (IOException e) {
                if (!ecoute.isClosed()) {
                    LOG.warn("Livestatus : connexion refusée", e);
                }
            }
        }
    }

    private void servir(Socket client) {
        try (client) {
            client.setSoTimeout((int) delaiLecture.toMillis());
            InputStream entree = new BufferedInputStream(client.getInputStream());
            boolean encore = true;
            while (encore) {
                List<String> lignes;
                try {
                    lignes = lireDemande(entree);
                } catch (ErreurLql e) {
                    client.getOutputStream().write(Format.ecrire(e.code(), message(e), true));
                    return;
                }
                if (lignes.isEmpty()) {
                    return;
                }
                encore = traiter(lignes, client);
            }
        } catch (SocketTimeoutException e) {
            LOG.debug("Livestatus : client muet, connexion fermée");
        } catch (IOException e) {
            LOG.debug("Livestatus : connexion interrompue", e);
        }
    }

    /** Lit jusqu'à la ligne vide ou la fin du flux ; borne la taille et la durée de la demande. */
    private List<String> lireDemande(InputStream entree) throws IOException {
        var lignes = new ArrayList<String>();
        var ligne = new ByteArrayOutputStream();
        int taille = 0;
        long debut = 0;
        for (int octet = entree.read(); octet != -1; octet = entree.read()) {
            if (debut == 0) {
                debut = System.nanoTime();
            } else if (System.nanoTime() - debut > delaiLecture.toNanos()) {
                throw new SocketTimeoutException("demande trop lente");
            }
            if (++taille > TAILLE_MAX) {
                throw new ErreurLql(400, "requête trop grosse");
            }
            if (octet != '\n') {
                ligne.write(octet);
                continue;
            }
            if (ligne.size() == 0) {
                return lignes;
            }
            lignes.add(ligne.toString(StandardCharsets.UTF_8));
            ligne.reset();
        }
        if (ligne.size() > 0) {
            lignes.add(ligne.toString(StandardCharsets.UTF_8));
        }
        return lignes;
    }

    /** Rend vrai si la connexion reste ouverte. */
    private boolean traiter(List<String> lignes, Socket client) throws IOException {
        LOG.debug("Livestatus reçu :\n{}", String.join("\n", lignes));
        boolean fixed16 = lignes.contains("ResponseHeader: fixed16");
        boolean garder = lignes.contains("KeepAlive: on");
        int code = 200;
        byte[] corps;
        try {
            switch (Analyseur.analyser(lignes)) {
                case Commande commande -> {
                    LOG.warn("Livestatus : commande non prise en charge : {}", commande.ligne());
                    return true;
                }
                case Requete requete -> corps = repondre(requete);
            }
        } catch (ErreurLql e) {
            LOG.warn("LQL non pris en charge : {}\n{}", e.getMessage(), String.join("\n", lignes));
            code = e.code();
            corps = message(e);
        } catch (RuntimeException e) {
            LOG.error("Livestatus : échec de la requête\n{}", String.join("\n", lignes), e);
            code = 400;
            corps = "erreur interne\n".getBytes(StandardCharsets.UTF_8);
        }
        client.getOutputStream().write(Format.ecrire(code, corps, fixed16));
        client.getOutputStream().flush();
        return garder;
    }

    private byte[] repondre(Requete requete) {
        Table table = donnees.table(requete.table())
                .orElseThrow(() -> new ErreurLql(404, "table inconnue : " + requete.table()));
        boolean avecColonnes = "on".equals(requete.entetes().get("ColumnHeaders"))
                || requete.colonnes().isEmpty() && requete.stats().isEmpty();
        return Format.corps(Executeur.executer(requete, table),
                requete.entetes().getOrDefault("OutputFormat", "csv"), avecColonnes);
    }

    private static byte[] message(ErreurLql e) {
        return (e.getMessage() + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
