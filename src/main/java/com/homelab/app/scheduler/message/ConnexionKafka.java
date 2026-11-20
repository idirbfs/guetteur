package com.homelab.app.scheduler.message;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Règles d'une connexion de type KAFKA et configuration du client Kafka qui en découle. Classe pure, sans état.
 *
 * <p>Les options sont une <b>liste blanche stricte</b> ({@code securityProtocol}, {@code saslMechanism},
 * {@code bootstrapServers}, {@code caPem}) : aucune propriété de client n'est lue de la base, donc ni classe
 * personnalisée, ni {@code sasl.jaas.config} fourni par l'utilisateur, ni désactivation de la vérification
 * du nom d'hôte TLS. La configuration JAAS est construite ici, avec la classe de module fixe du mécanisme, à
 * partir de l'identifiant de la connexion et du secret résolu par le {@code SecretProvider}.
 */
public final class ConnexionKafka {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final int PORT_PAR_DEFAUT = 9092;
    static final int MAX_SERVEURS = 10;
    static final int MAX_CA_OCTETS = 32 * 1024;

    private static final List<String> PROTOCOLES = List.of("PLAINTEXT", "SASL_PLAINTEXT", "SASL_SSL", "SSL");
    private static final List<String> MECANISMES = List.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    private static final List<String> OPTIONS_AUTORISEES =
            List.of("securityProtocol", "saslMechanism", "bootstrapServers", "caPem");

    private static final Pattern HOTE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,252}");
    private static final String DEBUT_CERTIFICAT = "-----BEGIN CERTIFICATE-----";

    private ConnexionKafka() {
    }

    private static boolean sasl(String protocole) {
        return protocole.startsWith("SASL_");
    }

    private static boolean tls(String protocole) {
        return protocole.endsWith("SSL");
    }

    /** Problème des options (déjà du JSON objet), nul si elles sont valides. */
    public static String problemeDOptions(JsonNode opts) {
        for (java.util.Iterator<String> noms = opts.fieldNames(); noms.hasNext(); ) {
            String nom = noms.next();
            if (!OPTIONS_AUTORISEES.contains(nom)) {
                return "Option Kafka non autorisée : " + nom + " (autorisées : "
                        + String.join(", ", OPTIONS_AUTORISEES) + ")";
            }
        }
        String protocole = texte(opts, "securityProtocol");
        if (!PROTOCOLES.contains(protocole)) {
            return "Options Kafka : le champ « securityProtocol » est obligatoire (" + String.join(", ", PROTOCOLES)
                    + ")";
        }
        String mecanisme = texte(opts, "saslMechanism");
        if (sasl(protocole)) {
            if (!MECANISMES.contains(mecanisme)) {
                return "Options Kafka : le champ « saslMechanism » est obligatoire avec " + protocole + " ("
                        + String.join(", ", MECANISMES) + ")";
            }
        } else if (opts.has("saslMechanism")) {
            return "Options Kafka : « saslMechanism » n'a de sens qu'avec un protocole SASL_*";
        }
        if (opts.has("caPem")) {
            if (!tls(protocole)) {
                return "Options Kafka : « caPem » n'a de sens qu'avec SSL ou SASL_SSL";
            }
            String pem = texte(opts, "caPem");
            if (!pem.startsWith(DEBUT_CERTIFICAT) || pem.length() > MAX_CA_OCTETS) {
                return "Options Kafka : « caPem » doit être un certificat PEM (" + DEBUT_CERTIFICAT + "…) de "
                        + (MAX_CA_OCTETS / 1024) + " Ko au plus";
            }
            if (pem.contains("PRIVATE KEY")) {
                return "Options Kafka : « caPem » ne doit contenir qu'un certificat public, jamais une clé privée";
            }
        }
        return null;
    }

    /**
     * Problème des champs qui se croisent (serveur d'amorçage, identifiant, référence du secret), nul si la
     * connexion est cohérente. Suppose les options déjà contrôlées par {@link #problemeDOptions}.
     */
    public static String problemeDeChamps(String host, Integer port, String username, String secretRef,
                                          String options) {
        JsonNode opts;
        try {
            opts = options == null || options.isBlank() ? null : MAPPER.readTree(options);
        } catch (Exception e) {
            return "Options : JSON invalide";
        }
        if (opts == null || !opts.isObject()) {
            return "Options obligatoires (objet JSON) pour une connexion KAFKA";
        }
        boolean hote = host != null && !host.isBlank();
        boolean liste = opts.has("bootstrapServers");
        if (hote == liste) {
            return "Connexion Kafka : serveur d'amorçage à donner soit par host/port, soit par "
                    + "options.bootstrapServers (un seul des deux)";
        }
        if (hote) {
            if (!HOTE.matcher(host.trim()).matches()) {
                return "Connexion Kafka : hôte invalide (nom ou adresse, sans port ni schéma) : " + host;
            }
            if (port != null && (port < 1 || port > 65535)) {
                return "Connexion Kafka : port invalide (1 à 65535) : " + port;
            }
        } else {
            String probleme = problemeDeServeurs(texte(opts, "bootstrapServers"));
            if (probleme != null) {
                return probleme;
            }
        }
        String protocole = texte(opts, "securityProtocol");
        boolean identifiant = username != null && !username.isBlank();
        boolean reference = secretRef != null && !secretRef.isBlank();
        if (sasl(protocole)) {
            if (!identifiant) {
                return "Connexion Kafka : un identifiant (username) est obligatoire avec " + protocole;
            }
            if (!reference) {
                return "Connexion Kafka : une référence de secret (secretRef) est obligatoire avec " + protocole;
            }
        } else if (identifiant || reference) {
            return "Connexion Kafka : identifiant et secretRef sont réservés aux protocoles SASL_* "
                    + "(ils seraient ignorés avec " + protocole + ")";
        }
        return null;
    }

    private static String problemeDeServeurs(String liste) {
        String[] entrees = liste.split(",", -1);
        if (entrees.length > MAX_SERVEURS) {
            return "Connexion Kafka : bootstrapServers admet " + MAX_SERVEURS + " serveurs au plus";
        }
        for (String entree : entrees) {
            String e = entree.trim();
            int deuxPoints = e.lastIndexOf(':');
            if (deuxPoints <= 0 || !HOTE.matcher(e.substring(0, deuxPoints)).matches() || !portValide(e.substring(deuxPoints + 1))) {
                return "Connexion Kafka : bootstrapServers attend des « hôte:port » séparés par des virgules (reçu : "
                        + entree + ")";
            }
        }
        return null;
    }

    private static boolean portValide(String texte) {
        if (!texte.matches("[0-9]{1,5}")) {
            return false;
        }
        int port = Integer.parseInt(texte);
        return port >= 1 && port <= 65535;
    }

    /** Liste {@code hôte:port,…} des serveurs d'amorçage de la connexion (port par défaut 9092). */
    public static String amorcage(Connexion connexion) {
        JsonNode opts = options(connexion);
        if (opts.has("bootstrapServers")) {
            List<String> serveurs = new ArrayList<>();
            for (String entree : texte(opts, "bootstrapServers").split(",")) {
                serveurs.add(entree.trim());
            }
            return String.join(",", serveurs);
        }
        return connexion.getHost().trim() + ":" + (connexion.getPort() != null ? connexion.getPort() : PORT_PAR_DEFAUT);
    }

    /**
     * Configuration commune au producteur et au client d'administration : serveurs, protocole, SASL et TLS.
     * Le mot de passe SASL ({@code secret}) vient du {@code SecretProvider} ; il n'est dans aucune autre donnée.
     * La vérification du nom d'hôte TLS est posée explicitement (HTTPS) et ne peut pas être désactivée.
     *
     * @throws IllegalArgumentException si un protocole SASL est demandé sans secret
     */
    public static Map<String, Object> configuration(Connexion connexion, String secret) {
        JsonNode opts = options(connexion);
        String protocole = texte(opts, "securityProtocol");
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("bootstrap.servers", amorcage(connexion));
        cfg.put("security.protocol", protocole);
        if (tls(protocole)) {
            cfg.put("ssl.endpoint.identification.algorithm", "https");
            if (opts.has("caPem")) {
                cfg.put("ssl.truststore.type", "PEM");
                cfg.put("ssl.truststore.certificates", texte(opts, "caPem"));
            }
        }
        if (sasl(protocole)) {
            if (secret == null) {
                throw new RequeteInvalide("Secret SASL absent pour la connexion " + connexion.getName());
            }
            String mecanisme = texte(opts, "saslMechanism");
            String module = "PLAIN".equals(mecanisme)
                    ? "org.apache.kafka.common.security.plain.PlainLoginModule"
                    : "org.apache.kafka.common.security.scram.ScramLoginModule";
            cfg.put("sasl.mechanism", mecanisme);
            cfg.put("sasl.jaas.config", module + " required username=\"" + echapperJaas(connexion.getUsername())
                    + "\" password=\"" + echapperJaas(secret) + "\";");
        }
        return cfg;
    }

    /** Valeur brute et forme échappée JAAS d'un secret : un message d'erreur du client peut reprendre l'une ou l'autre. */
    public static Set<String> formesDuSecret(String secret) {
        Set<String> formes = new LinkedHashSet<>();
        formes.add(secret);
        formes.add(echapperJaas(secret));
        return formes;
    }

    /** Échappe guillemet, antislash et fins de ligne : la valeur reste dans sa chaîne JAAS, sans injecter de clause. */
    static String echapperJaas(String valeur) {
        return valeur.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static JsonNode options(Connexion connexion) {
        try {
            JsonNode opts = MAPPER.readTree(connexion.getOptions() == null ? "" : connexion.getOptions());
            if (opts != null && opts.isObject()) {
                return opts;
            }
        } catch (Exception e) {
            // traité ci-dessous
        }
        throw new RequeteInvalide("Options de la connexion « " + connexion.getName() + " » invalides");
    }

    private static String texte(JsonNode noeud, String champ) {
        JsonNode valeur = noeud.path(champ);
        return valeur.isTextual() ? valeur.asText() : "";
    }
}
