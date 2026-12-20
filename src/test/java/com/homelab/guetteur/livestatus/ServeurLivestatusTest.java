package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ServeurLivestatusTest {

    private final ServeurLivestatus serveur = new ServeurLivestatus(new InetSocketAddress("127.0.0.1", 0),
            new Donnees(), Duration.ofMillis(300));

    @AfterEach
    void fermer() throws Exception {
        serveur.close();
    }

    private Socket client() throws IOException {
        var s = new Socket("127.0.0.1", serveur.port());
        s.setSoTimeout(2000);
        return s;
    }

    private static void envoyer(Socket s, String texte) throws IOException {
        s.getOutputStream().write(texte.getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    /** Lit une réponse fixed16 : rend « code corps » et vérifie que la longueur annoncée est celle en octets. */
    private static String reponse(InputStream in) throws IOException {
        String entete = new String(in.readNBytes(16), StandardCharsets.US_ASCII);
        assertEquals('\n', entete.charAt(15));
        int longueur = Integer.parseInt(entete.substring(4, 15).strip());
        byte[] corps = in.readNBytes(longueur);
        assertEquals(longueur, corps.length);
        return entete.substring(0, 3) + " " + new String(corps, StandardCharsets.UTF_8);
    }

    @Test
    void longueurEnOctetsAvecAccents() throws IOException {
        try (var s = client()) {
            envoyer(s, "GET services\nColumns: plugin_output\nOutputFormat: json\nResponseHeader: fixed16\n\n");
            assertEquals("200 [[\"PING OK - démonstration\"]]\n", reponse(s.getInputStream()));
            assertEquals(-1, s.getInputStream().read());
        }
    }

    @Test
    void deuxRequetesAvecKeepAlive() throws IOException {
        try (var s = client()) {
            String requete = "GET hosts\nColumns: name state\nResponseHeader: fixed16\nKeepAlive: on\n\n";
            envoyer(s, requete);
            assertEquals("200 guetteur-demo;0\n", reponse(s.getInputStream()));
            envoyer(s, requete);
            assertEquals("200 guetteur-demo;0\n", reponse(s.getInputStream()));
        }
    }

    @Test
    void entetesDeColonnesDemandes() throws IOException {
        try (var s = client()) {
            envoyer(s, "GET hosts\nColumns: name\nColumnHeaders: on\nOutputFormat: json\n\n");
            assertEquals("[[\"name\"],[\"guetteur-demo\"]]\n",
                    new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void tableInconnue(CapturedOutput sortie) throws IOException {
        try (var s = client()) {
            envoyer(s, "GET rien\nResponseHeader: fixed16\n\n");
            assertTrue(reponse(s.getInputStream()).startsWith("404 "));
        }
        assertTrue(sortie.getAll().contains("LQL non pris en charge : table inconnue : rien"));
    }

    @Test
    void formatInconnuRefuse() throws IOException {
        try (var s = client()) {
            envoyer(s, "GET hosts\nOutputFormat: python\nResponseHeader: fixed16\n\n");
            assertTrue(reponse(s.getInputStream()).startsWith("400 "));
        }
    }

    @Test
    void connexionMuetteFermee() throws IOException {
        try (var s = client()) {
            envoyer(s, "GET hosts\n");
            assertEquals(-1, s.getInputStream().read());
        }
    }

    @Test
    void requeteTropGrosseRefusee() throws IOException {
        try (var s = client()) {
            envoyer(s, "GET hosts\nFilter: name = " + "x".repeat(1_100_000));
            String recu;
            try {
                recu = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (java.net.SocketException coupee) {
                return; // fermeture alors que des octets restaient à lire : refus constaté
            }
            assertTrue(recu.contains("requête trop grosse"));
        }
    }

    @Test
    void commandeAccepteeEtTracee(CapturedOutput sortie) throws IOException {
        try (var s = client()) {
            envoyer(s, "COMMAND [1] DISABLE_NOTIFICATIONS\n\n");
            s.shutdownOutput();
            assertEquals(-1, s.getInputStream().read());
        }
        assertTrue(sortie.getAll().contains("commande non prise en charge"));
    }

    private String demander(String requete) throws IOException {
        try (var s = client()) {
            envoyer(s, requete + "ResponseHeader: fixed16\n\n");
            return reponse(s.getInputStream());
        }
    }

    @Test
    void tropDeColonnesRefuse() throws IOException {
        assertTrue(demander("GET columns\nColumns: " + "name ".repeat(501) + "\n").startsWith("400 trop de colonnes"));
    }

    @Test
    void tropDeLignesRefuse() throws IOException {
        assertTrue(demander("GET hosts\n" + "Negate:\n".repeat(5001)).startsWith("400 trop de lignes"));
    }

    @Test
    void beaucoupDeFiltresSansDebordement() throws IOException {
        String filtres = "Filter: name = guetteur-demo\n".repeat(4900);
        assertEquals("200 guetteur-demo\n", demander("GET hosts\nColumns: name\n" + filtres));
    }

    @Test
    void connexionsAuDelaDeLaLimiteFermees() throws Exception {
        var ouvertes = new java.util.ArrayList<Socket>();
        try (var borne = new ServeurLivestatus(new InetSocketAddress("127.0.0.1", 0), new Donnees(),
                Duration.ofSeconds(5))) {
            for (int i = 0; i < 100; i++) {
                ouvertes.add(new Socket("127.0.0.1", borne.port()));
            }
            try (var deTrop = new Socket("127.0.0.1", borne.port())) {
                deTrop.setSoTimeout(1000);
                assertEquals(-1, deTrop.getInputStream().read());
            }
        } finally {
            for (var s : ouvertes) {
                s.close();
            }
        }
    }

    @Test
    void argumentsDUneCommandeAbsentsDuJournal(CapturedOutput sortie) throws IOException {
        try (var s = client()) {
            envoyer(s, "COMMAND [1] CHANGE_CUSTOM_SVC_VAR;h;s;_SNMPCOMMUNITY;secret123\n\n");
            s.shutdownOutput();
            assertEquals(-1, s.getInputStream().read());
        }
        assertTrue(sortie.getAll().contains("CHANGE_CUSTOM_SVC_VAR"));
        org.junit.jupiter.api.Assertions.assertFalse(sortie.getAll().contains("secret123"));
    }
}
