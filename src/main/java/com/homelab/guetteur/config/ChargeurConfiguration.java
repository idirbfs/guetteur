package com.homelab.guetteur.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Lit des fichiers d'objets Nagios/Shinken. Tout ce qui n'est pas géré est refusé et nommé, jamais ignoré. */
public final class ChargeurConfiguration {

    private static final Map<String, Set<String>> DIRECTIVES = Map.of(
            "command", Set.of("command_name", "command_line"),
            "host", Set.of("use", "name", "register", "host_name", "alias", "address", "check_command",
                    "check_interval", "retry_interval", "max_check_attempts", "check_period"),
            "service", Set.of("use", "name", "register", "host_name", "service_description", "check_command",
                    "check_interval", "retry_interval", "max_check_attempts", "check_period"));
    private static final Pattern DEFINITION = Pattern.compile("define\\s+(\\w+)\\s*\\{");
    private static final Pattern RESSOURCE = Pattern.compile("(\\$USER\\d+\\$)\\s*=\\s*(.*)");
    private static final Pattern MACRO = Pattern.compile("\\$([A-Z0-9_]*)\\$");

    private record Objet(String type, String origine, Map<String, String> directives) {
    }

    private final List<Objet> objets = new ArrayList<>();
    private final Map<String, String> ressources = new HashMap<>();
    private final Map<String, Objet> modeles = new HashMap<>();
    private final Map<String, List<String>> commandes = new HashMap<>();

    public static Configuration charger(Path racine) {
        var chargeur = new ChargeurConfiguration();
        try (Stream<Path> fichiers = Files.walk(racine)) {
            for (Path fichier : fichiers.filter(f -> f.toString().endsWith(".cfg")).sorted().toList()) {
                chargeur.lire(fichier);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("configuration illisible : " + racine, e);
        }
        return chargeur.assembler();
    }

    private void lire(Path fichier) throws IOException {
        Objet courant = null;
        int numero = 0;
        for (String brute : Files.readAllLines(fichier)) {
            String origine = fichier + ":" + ++numero;
            String ligne = brute.strip();
            if (ligne.isEmpty() || ligne.startsWith("#") || ligne.startsWith(";")) {
                continue;
            }
            ligne = ligne.split("(?<!\\\\);", 2)[0].strip();
            if (courant == null) {
                Matcher definition = DEFINITION.matcher(ligne);
                Matcher ressource = RESSOURCE.matcher(ligne);
                if (ressource.matches()) {
                    ressources.put(ressource.group(1), ressource.group(2).strip());
                } else if (definition.matches() && DIRECTIVES.containsKey(definition.group(1))) {
                    courant = new Objet(definition.group(1), origine, new LinkedHashMap<>());
                } else {
                    throw new ErreurConfiguration(origine + " : non pris en charge : " + ligne);
                }
            } else if (ligne.equals("}")) {
                objets.add(courant);
                courant = null;
            } else {
                String[] mots = ligne.split("\\s+", 2);
                if (!DIRECTIVES.get(courant.type()).contains(mots[0])) {
                    throw new ErreurConfiguration(origine + " : directive non prise en charge : " + mots[0]);
                }
                courant.directives().put(mots[0], mots.length > 1 ? mots[1] : "");
            }
        }
        if (courant != null) {
            throw new ErreurConfiguration(courant.origine() + " : définition non fermée");
        }
    }

    private Configuration assembler() {
        for (Objet o : objets) {
            if (o.type().equals("command")) {
                String nom = exiger(o, o.directives(), "command_name");
                if (commandes.put(nom, decouper(o, exiger(o, o.directives(), "command_line"))) != null) {
                    throw new ErreurConfiguration(o.origine() + " : commande en double : " + nom);
                }
            } else if (o.directives().containsKey("name")) {
                modeles.put(o.type() + ":" + o.directives().get("name"), o);
            }
        }
        var hotes = new LinkedHashMap<String, Configuration.Supervise>();
        var services = new LinkedHashMap<String, Configuration.Supervise>();
        for (Objet o : objets) {
            if (!o.type().equals("host") || "0".equals(o.directives().get("register"))) {
                continue;
            }
            var d = heriter(o, new HashSet<>());
            String nom = exiger(o, d, "host_name");
            var hote = superviser(o, d, nom, null, d.getOrDefault("alias", nom), d.getOrDefault("address", nom));
            if (hotes.put(nom, hote) != null) {
                throw new ErreurConfiguration(o.origine() + " : hôte en double : " + nom);
            }
        }
        for (Objet o : objets) {
            if (!o.type().equals("service") || "0".equals(o.directives().get("register"))) {
                continue;
            }
            var d = heriter(o, new HashSet<>());
            String description = exiger(o, d, "service_description");
            for (String nom : exiger(o, d, "host_name").split("\\s*,\\s*")) {
                var hote = hotes.get(nom);
                if (hote == null) {
                    throw new ErreurConfiguration(o.origine() + " : hôte inconnu : " + nom);
                }
                var service = superviser(o, d, nom, description, hote.alias(), hote.adresse());
                if (services.put(nom + "\n" + description, service) != null) {
                    throw new ErreurConfiguration(o.origine() + " : service en double : " + nom + " / " + description);
                }
            }
        }
        return new Configuration(List.copyOf(hotes.values()), List.copyOf(services.values()));
    }

    /** Valeurs propres, puis celles des modèles de « use » dans l'ordre cité. */
    private Map<String, String> heriter(Objet o, Set<Objet> vus) {
        if (!vus.add(o)) {
            throw new ErreurConfiguration(o.origine() + " : héritage circulaire");
        }
        var resultat = new LinkedHashMap<>(o.directives());
        String use = o.directives().get("use");
        if (use != null) {
            for (String nom : use.split("\\s*,\\s*")) {
                Objet modele = modeles.get(o.type() + ":" + nom);
                if (modele == null) {
                    throw new ErreurConfiguration(o.origine() + " : modèle inconnu : " + nom);
                }
                heriter(modele, new HashSet<>(vus)).forEach((cle, valeur) -> {
                    if (!cle.equals("name") && !cle.equals("register")) {
                        resultat.putIfAbsent(cle, valeur);
                    }
                });
            }
        }
        return resultat;
    }

    private Configuration.Supervise superviser(Objet o, Map<String, String> d, String hote, String service,
            String alias, String adresse) {
        if (!d.getOrDefault("check_period", "24x7").equals("24x7")) {
            throw new ErreurConfiguration(o.origine() + " : seule la période 24x7 est prise en charge");
        }
        String commande = exiger(o, d, "check_command");
        String[] parties = commande.split("(?<!\\\\)!", -1);
        var modele = commandes.get(parties[0]);
        if (modele == null) {
            throw new ErreurConfiguration(o.origine() + " : commande inconnue : " + parties[0]);
        }
        var macros = new HashMap<String, String>();
        macros.put("$HOSTNAME$", hote);
        macros.put("$HOSTALIAS$", alias);
        macros.put("$HOSTADDRESS$", adresse);
        macros.put("$SERVICEDESC$", service == null ? "" : service);
        for (int i = 1; i <= 32; i++) {
            macros.put("$ARG" + i + "$", i < parties.length ? parties[i].replace("\\!", "!") : "");
        }
        macros.putAll(ressources);
        // shortcut: un $ARGn$ contenant des espaces reste UN argument (le shell de Nagios le découperait) ;
        // à revoir si la configuration réelle compte dessus.
        var arguments = modele.stream()
                .map(a -> MACRO.matcher(a).replaceAll(m -> {
                    String valeur = macros.get(m.group());
                    if (valeur == null) {
                        throw new ErreurConfiguration(o.origine() + " : macro inconnue : " + m.group());
                    }
                    return Matcher.quoteReplacement(valeur);
                }))
                .toList();
        return new Configuration.Supervise(hote, service, alias, adresse, commande, arguments,
                minutes(o, d, "check_interval", 5), minutes(o, d, "retry_interval", 1),
                (int) nombre(o, d, "max_check_attempts", 3));
    }

    private static List<String> decouper(Objet o, String ligne) {
        var arguments = new ArrayList<String>();
        var courant = new StringBuilder();
        char guillemet = 0;
        boolean commence = false;
        for (char c : ligne.toCharArray()) {
            if (guillemet != 0) {
                if (c == guillemet) {
                    guillemet = 0;
                } else {
                    courant.append(c);
                }
            } else if (c == '"' || c == '\'') {
                guillemet = c;
                commence = true;
            } else if (Character.isWhitespace(c)) {
                if (commence) {
                    arguments.add(courant.toString());
                    courant.setLength(0);
                    commence = false;
                }
            } else if ("|;&<>`".indexOf(c) >= 0) {
                throw new ErreurConfiguration(o.origine() + " : syntaxe shell non prise en charge : " + c
                        + " (en faire un script)");
            } else {
                courant.append(c);
                commence = true;
            }
        }
        if (guillemet != 0) {
            throw new ErreurConfiguration(o.origine() + " : guillemet non fermé");
        }
        if (commence) {
            arguments.add(courant.toString());
        }
        return arguments;
    }

    private static String exiger(Objet o, Map<String, String> d, String directive) {
        String valeur = d.get(directive);
        if (valeur == null || valeur.isBlank()) {
            throw new ErreurConfiguration(o.origine() + " : directive obligatoire absente : " + directive);
        }
        return valeur;
    }

    private static double nombre(Objet o, Map<String, String> d, String directive, double defaut) {
        try {
            double n = d.containsKey(directive) ? Double.parseDouble(d.get(directive)) : defaut;
            if (n > 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // message commun ci-dessous
        }
        throw new ErreurConfiguration(o.origine() + " : " + directive + " doit être un nombre positif");
    }

    private static Duration minutes(Objet o, Map<String, String> d, String directive, double defaut) {
        return Duration.ofMillis(Math.round(nombre(o, d, directive, defaut) * 60_000));
    }
}
