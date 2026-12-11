package com.homelab.guetteur.execution;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Les options de {@code check_nrpe} que le client interne comprend : {@code -H -p -c -a -t -n -u -2}. Toute autre option
 * (paquets v3, certificats, IPv4/IPv6 forcés…) ou valeur invalide renvoie {@code vide} : le contrôle est alors confié au
 * vrai binaire, qui garde son comportement et ses messages.
 */
record OptionsCheckNrpe(String hote, int port, String commande, boolean tls, boolean inconnuSiDelai, Duration delai) {

    private static final int PORT_DEFAUT = 5666;
    private static final Duration DELAI_DEFAUT = Duration.ofSeconds(10);

    static Optional<OptionsCheckNrpe> lire(List<String> arguments) {
        String hote = null;
        String commande = null;
        int port = PORT_DEFAUT;
        boolean tls = true;
        boolean inconnu = false;
        Duration delai = DELAI_DEFAUT;
        var parametres = new ArrayList<String>();
        try {
            for (int i = 0; i < arguments.size(); i++) {
                switch (arguments.get(i)) {
                    case "-H" -> hote = valeur(arguments, ++i);
                    case "-c" -> commande = valeur(arguments, ++i);
                    case "-p" -> port = Integer.parseInt(valeur(arguments, ++i));
                    case "-t" -> delai = Duration.ofSeconds(Integer.parseInt(valeur(arguments, ++i)));
                    case "-n" -> tls = false;
                    case "-u" -> inconnu = true;
                    case "-2" -> {
                        // paquets v2 : ce que parle le client
                    }
                    // -a est la dernière option de check_nrpe : tout ce qui suit est argument de la commande
                    case "-a" -> {
                        parametres.addAll(arguments.subList(i + 1, arguments.size()));
                        i = arguments.size();
                    }
                    default -> {
                        return Optional.empty();
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (hote == null || commande == null || port < 1 || port > 65535 || delai.isZero() || delai.isNegative()) {
            return Optional.empty();
        }
        if (!parametres.isEmpty()) {
            commande = commande + "!" + String.join("!", parametres);
        }
        return Optional.of(new OptionsCheckNrpe(hote, port, commande, tls, inconnu, delai));
    }

    private static String valeur(List<String> arguments, int i) {
        if (i >= arguments.size()) {
            throw new IllegalArgumentException("valeur manquante");
        }
        return arguments.get(i);
    }
}
