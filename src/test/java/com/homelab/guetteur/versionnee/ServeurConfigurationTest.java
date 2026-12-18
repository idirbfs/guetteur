package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.distant.Jeton;
import com.homelab.guetteur.suivi.Base;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

class ServeurConfigurationTest {

    private static final String DATE = "2027-01-01T00:00:00+01:00";

    private Base base;
    private DepotVersions depot;
    private ServeurConfiguration serveur;
    private final AtomicLong horloge = new AtomicLong(1_000_000);

    @BeforeEach
    void demarrer() {
        base = Base.memoire();
        depot = new DepotVersions(base);
        var jetons = new JetonsApplications(
                Map.of("web", Jeton.empreinte("secret-web"), "bdd", Jeton.empreinte("secret-bdd")));
        serveur = new ServeurConfiguration(depot, jetons, horloge::get, Duration.ofHours(1));
        serveur.demarrer(new InetSocketAddress("127.0.0.1", 0), null);
    }

    @AfterEach
    void arreter() {
        serveur.close();
        base.close();
    }

    private record Reponse(int statusCode, String body) {
    }

    /**
     * HttpURLConnection et non HttpClient : HttpClient initialise le contexte TLS par défaut du JDK, qui lit une seule fois
     * {@code jdk.tls.disabledAlgorithms} ; ClientNrpe doit la modifier avant (voir ClientNrpeTest).
     */
    private Reponse appeler(String methode, String chemin, String jeton, String corps) throws Exception {
        var connexion = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + chemin).toURL()
                .openConnection();
        connexion.setRequestMethod(methode);
        if (jeton != null) {
            connexion.setRequestProperty("Authorization", "Bearer " + jeton);
        }
        if (corps != null) {
            connexion.setDoOutput(true);
            connexion.getOutputStream().write(corps.getBytes(StandardCharsets.UTF_8));
        }
        int code = connexion.getResponseCode();
        try (var flux = code >= 400 ? connexion.getErrorStream() : connexion.getInputStream()) {
            return new Reponse(code, new String(flux.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Map<String, Object> json(String texte) {
        return JsonMapper.shared().readValue(texte, new TypeReference<Map<String, Object>>() { });
    }

    private long lot(String application, Statut statut, long activation) {
        long v = depot.version(application, "h.cfg", "e" + activation + statut,
                FichierDecoupe.decouper("define host {\n    host_name " + application + "\n}\n"), 1);
        return depot.creerLot(application, Origine.SCRUTATION, activation, statut, Map.of("h.cfg", v), "", 1);
    }

    @Test
    void sansJetonRepond401() throws Exception {
        String corps = "{\"application\":\"web\",\"activableLe\":\"" + DATE + "\"}";
        assertEquals(401, appeler("POST", "/configuration/annonces", null, corps).statusCode());
        assertEquals(401, appeler("POST", "/configuration/annonces", "inconnu", corps).statusCode());
        assertTrue(depot.annonceOuverte("web", horloge.get()).isEmpty());
    }

    @Test
    void unJetonDUneAutreApplicationRepond403AuLieuDeChangerLaBase() throws Exception {
        String corps = "{\"application\":\"web\",\"activableLe\":\"" + DATE + "\"}";
        assertEquals(403, appeler("POST", "/configuration/annonces", "secret-bdd", corps).statusCode());
        assertTrue(depot.annonceOuverte("web", horloge.get()).isEmpty());
        long lotWeb = lot("web", Statut.PROGRAMME, 5);
        assertEquals(403, appeler("POST", "/configuration/lots/" + lotWeb + "/annuler", "secret-bdd", null).statusCode());
        assertEquals(Statut.PROGRAMME, depot.lot(lotWeb).orElseThrow().statut());
        assertEquals(403, appeler("GET", "/configuration/applications/web/lots", "secret-bdd", null).statusCode());
        assertEquals(403, appeler("POST", "/configuration/applications/web/retour", "secret-bdd",
                "{\"lot\":" + lotWeb + "}").statusCode());
    }

    @Test
    void uneAnnonceValideRepond201EtEstEnBase() throws Exception {
        var reponse = appeler("POST", "/configuration/annonces", "secret-web",
                "{\"application\":\"web\",\"activableLe\":\"" + DATE + "\"}");
        assertEquals(201, reponse.statusCode(), reponse.body());
        var corps = json(reponse.body());
        assertEquals(horloge.get() + 3600, ((Number) corps.get("expireLe")).longValue());
        var annonce = depot.annonceOuverte("web", horloge.get()).orElseThrow();
        assertEquals(((Number) corps.get("annonce")).longValue(), annonce.id());
        assertEquals(OffsetDateTime.parse(DATE).toEpochSecond(), annonce.activation());
    }

    @Test
    void uneDatePasseeOuIllisibleRepond400() throws Exception {
        assertEquals(400, appeler("POST", "/configuration/annonces", "secret-web",
                "{\"application\":\"web\",\"activableLe\":\"1970-01-01T00:00:00Z\"}").statusCode());
        assertEquals(400, appeler("POST", "/configuration/annonces", "secret-web",
                "{\"application\":\"web\",\"activableLe\":\"demain\"}").statusCode());
        assertEquals(400, appeler("POST", "/configuration/annonces", "secret-web", "pas du json").statusCode());
        assertEquals(400, appeler("POST", "/configuration/annonces", "secret-web", "{\"application\":\"web\"}")
                .statusCode());
        assertTrue(depot.annonceOuverte("web", horloge.get()).isEmpty());
    }

    @Test
    void listerLesLots() throws Exception {
        long a = lot("web", Statut.ACTIF, 10);
        long b = lot("web", Statut.PROGRAMME, 20);
        lot("bdd", Statut.PROGRAMME, 20);
        var reponse = appeler("GET", "/configuration/applications/web/lots", "secret-web", null);
        assertEquals(200, reponse.statusCode());
        List<Map<String, Object>> lots = JsonMapper.shared().readValue(reponse.body(),
                new TypeReference<List<Map<String, Object>>>() { });
        assertEquals(2, lots.size());
        assertEquals(b, ((Number) lots.get(0).get("id")).longValue());
        assertEquals("PROGRAMME", lots.get(0).get("statut"));
        assertEquals("SCRUTATION", lots.get(0).get("origine"));
        assertEquals(20, ((Number) lots.get(0).get("activation")).longValue());
        assertEquals(a, ((Number) lots.get(1).get("id")).longValue());
    }

    @Test
    void annulerUnLotProgrammeEtRefuserUnDeuxiemeAppel() throws Exception {
        long id = lot("web", Statut.PROGRAMME, 20);
        assertEquals(200, appeler("POST", "/configuration/lots/" + id + "/annuler", "secret-web", null).statusCode());
        assertEquals(Statut.ANNULE, depot.lot(id).orElseThrow().statut());
        assertEquals(409, appeler("POST", "/configuration/lots/" + id + "/annuler", "secret-web", null).statusCode());
        assertEquals(404, appeler("POST", "/configuration/lots/999/annuler", "secret-web", null).statusCode());
    }

    @Test
    void unRetourEnArriereCreeUnLotDeRetour() throws Exception {
        long ancien = lot("web", Statut.REMPLACE, 10);
        long programme = lot("web", Statut.PROGRAMME, 2_000_000);
        var reponse = appeler("POST", "/configuration/applications/web/retour", "secret-web",
                "{\"lot\":" + ancien + "}");
        assertEquals(201, reponse.statusCode(), reponse.body());
        long nouveau = ((Number) json(reponse.body()).get("id")).longValue();
        var lot = depot.lot(nouveau).orElseThrow();
        assertEquals(Origine.RETOUR, lot.origine());
        assertEquals(Statut.PROGRAMME, lot.statut());
        assertEquals(horloge.get(), lot.activation());
        assertEquals(depot.lot(ancien).orElseThrow().fichiers(), lot.fichiers());
        assertEquals(Statut.REMPLACE, depot.lot(programme).orElseThrow().statut(),
                "un lot programmé plus tard ne doit pas défaire le retour");
    }

    @Test
    void unRetourVersLeLotDUneAutreApplicationOuRefuseRepond409() throws Exception {
        long autre = lot("bdd", Statut.ACTIF, 10);
        long refuse = lot("web", Statut.REFUSE, 10);
        assertEquals(409, appeler("POST", "/configuration/applications/web/retour", "secret-web",
                "{\"lot\":" + autre + "}").statusCode());
        assertEquals(409, appeler("POST", "/configuration/applications/web/retour", "secret-web",
                "{\"lot\":" + refuse + "}").statusCode());
        assertEquals(404, appeler("POST", "/configuration/applications/web/retour", "secret-web", "{\"lot\":999}")
                .statusCode());
    }

    @Test
    void unRetourAvecUneDatePasseeSeFaitToutDeSuite() throws Exception {
        long ancien = lot("web", Statut.REMPLACE, 10);
        var reponse = appeler("POST", "/configuration/applications/web/retour", "secret-web",
                "{\"lot\":" + ancien + ",\"activableLe\":\"1970-01-02T00:00:00Z\"}");
        assertEquals(201, reponse.statusCode(), reponse.body());
        long nouveau = ((Number) json(reponse.body()).get("id")).longValue();
        assertEquals(horloge.get(), depot.lot(nouveau).orElseThrow().activation(),
                "une date passée ferait passer le retour derrière le lot actif, qui ne bougerait pas");
    }
}
