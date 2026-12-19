package com.homelab.guetteur.versionnee;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * L'endpoint des applications qui publient une configuration : annonce d'une date d'activation, liste des lots, annulation
 * d'un lot programmé, retour arrière. Chaque appel porte {@code Authorization: Bearer <jeton>} ; un jeton ne permet de
 * toucher qu'à son application.
 */
public class ServeurConfiguration implements AutoCloseable {
    private static final String JETON_AUTRE_APPLICATION = "ce jeton n'est pas celui de l'application ";
    private static final String ACTIVABLE_LE = "activableLe";
    private static final String LOT_INCONNU = "lot inconnu";


    private static final Logger LOG = LoggerFactory.getLogger(ServeurConfiguration.class);

    private static final class Refus extends RuntimeException {
        final int code;

        Refus(int code, String message) {
            super(message);
            this.code = code;
        }

        Refus(int code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }
    }

    private record Reponse(int code, Object corps) {
    }

    private final DepotVersions depot;
    private final JetonsApplications jetons;
    private final LongSupplier horloge;
    private final Duration validiteAnnonce;
    private HttpServer serveur;
    private volatile int corpsMax = 1_000_000;

    public ServeurConfiguration(DepotVersions depot, JetonsApplications jetons, LongSupplier horloge,
            Duration validiteAnnonce) {
        this.depot = depot;
        this.jetons = jetons;
        this.horloge = horloge;
        this.validiteAnnonce = validiteAnnonce;
    }

    /** @param corpsMax octets au plus d'un corps de requête ; au-delà : 413 */
    public ServeurConfiguration avecCorpsMax(int corpsMax) {
        this.corpsMax = corpsMax;
        return this;
    }

    /** @param tls {@code null} : HTTP en clair (réservé à la boucle locale) */
    public void demarrer(InetSocketAddress adresse, SSLContext tls) {
        try {
            if (tls == null) {
                serveur = HttpServer.create(adresse, 0);
            } else {
                var https = HttpsServer.create(adresse, 0);
                https.setHttpsConfigurator(new HttpsConfigurator(tls));
                serveur = https;
            }
        } catch (IOException e) {
            throw new IllegalStateException("serveur de configuration impossible sur " + adresse, e);
        }
        serveur.createContext("/", this::traiter);
        serveur.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        serveur.start();
        LOG.info("Serveur de configuration à l'écoute sur {}", serveur.getAddress());
    }

    public int port() {
        return serveur.getAddress().getPort();
    }

    @Override
    public void close() {
        if (serveur != null) {
            serveur.stop(0);
        }
    }

    private void traiter(HttpExchange echange) throws IOException {
        Reponse reponse;
        try {
            reponse = router(echange);
        } catch (Refus refus) {
            reponse = new Reponse(refus.code, Map.of("erreur", refus.getMessage()));
        } catch (RuntimeException e) {
            LOG.error("Erreur interne du serveur de configuration", e);
            reponse = new Reponse(500, Map.of("erreur", "erreur interne"));
        }
        byte[] octets = JsonMapper.shared().writeValueAsString(reponse.corps()).getBytes(StandardCharsets.UTF_8);
        echange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        echange.sendResponseHeaders(reponse.code(), octets.length);
        try (var sortie = echange.getResponseBody()) {
            sortie.write(octets);
        }
        LOG.info("Configuration HTTP {} {} -> {}", echange.getRequestMethod(), echange.getRequestURI().getPath(),
                reponse.code());
    }

    private Reponse router(HttpExchange echange) throws IOException {
        String methode = echange.getRequestMethod();
        String[] s = echange.getRequestURI().getPath().replaceAll("^/+|/+$", "").split("/");
        if (s.length < 2 || !"configuration".equals(s[0])) {
            throw new Refus(404, "route inconnue");
        }
        if (s.length == 2 && "annonces".equals(s[1])) {
            exiger(methode, "POST");
            return annoncer(echange);
        }
        if (s.length == 4 && "applications".equals(s[1]) && "lots".equals(s[3])) {
            exiger(methode, "GET");
            autoriser(echange, s[2]);
            return new Reponse(200, depot.lots(s[2]).stream().map(ServeurConfiguration::vue).toList());
        }
        if (s.length == 4 && "applications".equals(s[1]) && "retour".equals(s[3])) {
            exiger(methode, "POST");
            autoriser(echange, s[2]);
            return retour(echange, s[2]);
        }
        if (s.length == 4 && "lots".equals(s[1]) && "annuler".equals(s[3])) {
            exiger(methode, "POST");
            return annuler(echange, s[2]);
        }
        throw new Refus(404, "route inconnue");
    }

    private static void exiger(String methode, String attendue) {
        if (!methode.equals(attendue)) {
            throw new Refus(405, "méthode " + methode + " non permise");
        }
    }

    /** 401 sans jeton connu, 403 si le jeton est celui d'une autre application. */
    private String authentifier(HttpExchange echange) {
        String enTete = echange.getRequestHeaders().getFirst("Authorization");
        String jeton = enTete != null && enTete.startsWith("Bearer ") ? enTete.substring(7).strip() : null;
        return jetons.application(jeton).orElseThrow(() -> new Refus(401, "jeton absent ou inconnu"));
    }

    private void autoriser(HttpExchange echange, String application) {
        if (!authentifier(echange).equals(application)) {
            throw new Refus(403, JETON_AUTRE_APPLICATION + application);
        }
    }

    private Reponse annoncer(HttpExchange echange) throws IOException {
        String jeton = authentifier(echange);
        var corps = corps(echange);
        String application = texte(corps, "application");
        if (!jeton.equals(application)) {
            throw new Refus(403, JETON_AUTRE_APPLICATION + application);
        }
        long activation = date(corps, ACTIVABLE_LE, true);
        long maintenant = horloge.getAsLong();
        if (activation < maintenant) {
            throw new Refus(400, "activableLe est dans le passé");
        }
        long expiration = maintenant + validiteAnnonce.toSeconds();
        long id = depot.annoncer(application, activation, maintenant, expiration);
        return new Reponse(201, Map.of("annonce", id, "expireLe", expiration));
    }

    private Reponse annuler(HttpExchange echange, String identifiant) {
        String jeton = authentifier(echange);
        Lot lot = depot.lot(numero(identifiant)).orElseThrow(() -> new Refus(404, LOT_INCONNU));
        if (!jeton.equals(lot.application())) {
            throw new Refus(403, JETON_AUTRE_APPLICATION + lot.application());
        }
        if (lot.statut() != Statut.PROGRAMME) {
            throw new Refus(409, "seul un lot programmé s'annule, celui-ci est " + lot.statut());
        }
        depot.statut(lot.id(), Statut.ANNULE, "annulé par l'application");
        return new Reponse(200, vue(depot.lot(lot.id()).orElseThrow()));
    }

    private Reponse retour(HttpExchange echange, String application) throws IOException {
        var corps = corps(echange);
        Object brut = corps.get("lot");
        if (!(brut instanceof Number numero)) {
            throw new Refus(400, "lot manquant");
        }
        Lot source = depot.lot(numero.longValue()).orElseThrow(() -> new Refus(404, LOT_INCONNU));
        if (!source.application().equals(application)) {
            throw new Refus(409, "ce lot est celui d'une autre application");
        }
        if (source.statut() == Statut.REFUSE) {
            throw new Refus(409, "ce lot a été refusé : il n'a jamais été valide");
        }
        long maintenant = horloge.getAsLong();
        // une date passée ferait passer le retour derrière le lot actif, qui resterait en place : tout de suite
        long activation = corps.containsKey(ACTIVABLE_LE) ? Math.max(date(corps, ACTIVABLE_LE, false), maintenant)
                : maintenant;
        long id = depot.copierLot(source.id(), activation, maintenant);
        depot.remplacerProgrammes(application, activation, id);
        return new Reponse(201, vue(depot.lot(id).orElseThrow()));
    }

    private static long numero(String texte) {
        try {
            return Long.parseLong(texte);
        } catch (NumberFormatException e) {
            throw new Refus(404, LOT_INCONNU);
        }
    }

    private static Map<String, Object> vue(Lot lot) {
        var vue = new LinkedHashMap<String, Object>();
        vue.put("id", lot.id());
        vue.put("application", lot.application());
        vue.put("origine", lot.origine().name());
        vue.put("activation", lot.activation());
        vue.put("statut", lot.statut().name());
        vue.put("raison", lot.raison());
        vue.put("fichiers", List.copyOf(new java.util.TreeSet<>(lot.fichiers().keySet())));
        return vue;
    }

    private Map<String, Object> corps(HttpExchange echange) throws IOException {
        byte[] octets = echange.getRequestBody().readNBytes(corpsMax + 1);
        if (octets.length > corpsMax) {
            throw new Refus(413, "corps trop gros");
        }
        try {
            Map<String, Object> corps = JsonMapper.shared().readValue(new String(octets, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            if (corps == null) {
                throw new Refus(400, "corps JSON attendu");
            }
            return corps;
        } catch (tools.jackson.core.JacksonException e) {
            throw new Refus(400, "corps JSON illisible", e);
        }
    }

    private static String texte(Map<String, Object> corps, String nom) {
        if (!(corps.get(nom) instanceof String valeur) || valeur.isBlank()) {
            throw new Refus(400, nom + " manquant");
        }
        return valeur;
    }

    private static long date(Map<String, Object> corps, String nom, boolean exigee) {
        if (!corps.containsKey(nom) && !exigee) {
            throw new Refus(400, nom + " manquant");
        }
        try {
            return OffsetDateTime.parse(texte(corps, nom)).toEpochSecond();
        } catch (DateTimeParseException e) {
            throw new Refus(400, nom + " illisible (ISO 8601 avec décalage, ex. 2027-01-01T00:00:00+01:00)");
        }
    }
}
