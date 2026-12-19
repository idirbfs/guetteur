package com.homelab.guetteur.distant;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** La ligne de commande {@code --worker} : un processus sans Spring, sans base ni Redis. */
public final class ProgrammeWorker {
    private static final String SERVEUR = "serveur";
    private static final String JETON_FICHIER = "jeton-fichier";


    private static final Set<String> CONNUES = Set.of(SERVEUR, "nom", JETON_FICHIER, "ca", "plugins", "places");
    private static final String USAGE = """
            Usage : --worker --serveur=hôte:port[,secours:port] --nom=NOM --jeton-fichier=FICHIER
                    [--ca=CERTIFICAT.pem] [--plugins=/usr/lib/nagios/plugins] [--places=100]""";

    private ProgrammeWorker() {
    }

    /** Ne revient qu'en cas d'erreur de ligne de commande (code 2). */
    public static int executer(String[] arguments, PrintStream sortie) {
        try {
            creer(arguments).tourner();
            return 0;
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            sortie.println(e.getMessage());
            sortie.println(USAGE);
            return 2;
        }
    }

    static Worker creer(String[] arguments) throws IOException {
        Map<String, String> options = new HashMap<>();
        for (String argument : arguments) {
            if ("--worker".equals(argument)) {
                continue;
            }
            String[] paire = argument.split("=", 2);
            String cle = paire[0].replaceFirst("^--", "");
            if (paire.length != 2 || !CONNUES.contains(cle)) {
                throw new IllegalArgumentException("argument inconnu : " + paire[0]);
            }
            options.put(cle, paire[1]);
        }
        for (String requise : new String[] {SERVEUR, "nom", JETON_FICHIER}) {
            if (!options.containsKey(requise)) {
                throw new IllegalArgumentException("--" + requise + " est obligatoire");
            }
        }
        var serveurs = Arrays.stream(options.get(SERVEUR).split(",")).map(adresse -> {
            int deux = adresse.lastIndexOf(':');
            if (deux < 1) {
                throw new IllegalArgumentException("adresse sans port : " + adresse);
            }
            return new InetSocketAddress(adresse.substring(0, deux), Integer.parseInt(adresse.substring(deux + 1)));
        }).toList();
        return new Worker(serveurs, options.containsKey("ca") ? Tls.client(Path.of(options.get("ca"))) : null,
                options.get("nom"), Files.readString(Path.of(options.get(JETON_FICHIER))).strip(),
                Integer.parseInt(options.getOrDefault("places", "100")),
                Arrays.stream(options.getOrDefault("plugins", "/usr/lib/nagios/plugins").split(",")).map(Path::of)
                        .toList());
    }
}
