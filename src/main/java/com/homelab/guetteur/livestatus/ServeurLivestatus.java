package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;
import com.homelab.guetteur.modele.Table;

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
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Serveur Livestatus : ni authentification ni chiffrement, à ne lier qu'à une adresse réservée à Thruk. */
public class ServeurLivestatus implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServeurLivestatus.class);

    /**
     * Bornes du serveur : connexions simultanées, octets d'une demande, caractères d'une demande dans le journal, et
     * bornes de l'analyse d'une requête.
     */
    public record Reglages(int connexionsMax, int tailleMax, int journalMax, Analyseur.Limites requete) {
        public static final Reglages DEFAUT = new Reglages(100, 1 << 20, 8000, Analyseur.Limites.DEFAUT);
    }

    private final Reglages reglages;
    private final Semaphore places;

    private final ServerSocket ecoute;
    private final Donnees donnees;
    private final Duration delaiLecture;
    private final Consumer<String> commandes;

    public ServeurLivestatus(InetSocketAddress adresse, Donnees donnees, Duration delaiLecture) {
        this(adresse, donnees, delaiLecture, c -> LOG.warn("Livestatus : commande non prise en charge : {}",
                apercu(List.of("COMMAND " + c), Reglages.DEFAUT.journalMax())));
    }

    public ServeurLivestatus(InetSocketAddress adresse, Donnees donnees, Duration delaiLecture,
            Consumer<String> commandes) {
        this(adresse, donnees, delaiLecture, commandes, Reglages.DEFAUT);
    }

    public ServeurLivestatus(InetSocketAddress adresse, Donnees donnees, Duration delaiLecture,
            Consumer<String> commandes, Reglages reglages) {
        this.reglages = reglages;
        this.places = new Semaphore(reglages.connexionsMax());
        this.commandes = commandes;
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
                if (!places.tryAcquire()) {
                    LOG.warn("Livestatus : plus de {} connexions, client refusé", reglages.connexionsMax());
                    client.close();
                    continue;
                }
                Thread.ofVirtual().name("livestatus-client").start(() -> {
                    try {
                        servir(client);
                    } finally {
                        places.release();
                    }
                });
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
            if (++taille > reglages.tailleMax()) {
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
        LOG.debug("Livestatus reçu :\n{}", apercu(lignes, reglages.journalMax()));
        boolean fixed16 = lignes.contains("ResponseHeader: fixed16");
        boolean garder = lignes.contains("KeepAlive: on");
        int code = 200;
        byte[] corps;
        try {
            switch (new Analyseur(reglages.requete()).lire(lignes)) {
                case Commande commande -> {
                    // Thruk peut envoyer plusieurs commandes sans ligne vide entre elles
                    lignes.stream().filter(l -> l.startsWith("COMMAND ")).forEach(l -> commandes.accept(l.substring(8)));
                    return true;
                }
                case Requete requete -> corps = repondre(requete);
            }
        } catch (ErreurLql e) {
            LOG.warn("LQL non pris en charge : {}\n{}", e.getMessage(), apercu(lignes, reglages.journalMax()));
            code = e.code();
            corps = message(e);
        } catch (RuntimeException e) {
            LOG.error("Livestatus : échec de la requête\n{}", apercu(lignes, reglages.journalMax()), e);
            code = 400;
            corps = "erreur interne\n".getBytes(StandardCharsets.UTF_8);
        }
        client.getOutputStream().write(Format.ecrire(code, corps, fixed16));
        client.getOutputStream().flush();
        return garder;
    }

    private byte[] repondre(Requete requete) {
        Table table = donnees.table(requete.table(), requete.periode())
                .orElseThrow(() -> new ErreurLql(404, "table inconnue : " + requete.table()));
        String utilisateur = requete.entetes().get("AuthUser");
        if (utilisateur != null) {
            String nom = table.nom();
            table = new Table(nom, table.colonnes(),
                    table.lignes().stream().filter(l -> donnees.visible(nom, l, utilisateur)).toList());
        }
        boolean avecColonnes = "on".equals(requete.entetes().get("ColumnHeaders"))
                || requete.colonnes().isEmpty() && requete.stats().isEmpty();
        return Format.corps(Executeur.executer(requete, table),
                requete.entetes().getOrDefault("OutputFormat", "csv"), avecColonnes);
    }

    /** Pour le journal : jamais les arguments d'une commande (secrets possibles), taille bornée. */
    private static String apercu(List<String> lignes, int journalMax) {
        String texte = lignes.stream()
                .map(l -> l.startsWith("COMMAND")
                        ? l.replaceFirst("^(COMMAND \\[\\d*\\] [A-Z0-9_]+)?.*", "$1 (arguments masqués)")
                        : l)
                .map(l -> l.replaceAll("\\p{Cntrl}", "?"))
                .collect(Collectors.joining("\n"));
        return texte.length() > journalMax ? texte.substring(0, journalMax) + "…" : texte;
    }

    private static byte[] message(ErreurLql e) {
        return (e.getMessage() + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
