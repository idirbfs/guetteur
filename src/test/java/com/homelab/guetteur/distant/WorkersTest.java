package com.homelab.guetteur.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.execution.ResultatControle;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkersTest {

    @TempDir
    Path plugins;

    private final List<AutoCloseable> aFermer = new ArrayList<>();
    private String plugin;

    @BeforeEach
    void preparer() throws IOException {
        Path script = Files.writeString(plugins.resolve("dire"), "#!/bin/sh\necho \"OK $1 | t=1\"\nexit 0\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        plugin = script.toString();
    }

    @AfterEach
    void fermer() throws Exception {
        for (var ferme : aFermer.reversed()) {
            ferme.close();
        }
    }

    private ServeurWorkers serveur(SSLContext tls) throws IOException {
        var serveur = new ServeurWorkers(new InetSocketAddress("127.0.0.1", 0), tls,
                List.of(Jeton.de("w1", "dmz", "secret-1"), Jeton.de("w2", "interne", "secret-2")),
                Duration.ofSeconds(5));
        aFermer.add(serveur);
        return serveur;
    }

    private Worker worker(ServeurWorkers serveur, SSLContext tls, String nom, String jeton) {
        var worker = new Worker(List.of(new InetSocketAddress("127.0.0.1", serveur.port())), tls, nom, jeton, 4,
                List.of(plugins));
        aFermer.add(worker);
        Thread.ofPlatform().daemon().start(worker::tourner);
        return worker;
    }

    private static void attendre(BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < fin, "condition jamais remplie");
            Thread.sleep(20);
        }
    }

    private static ResultatControle obtenir(ServeurWorkers serveur, String zone, List<String> arguments)
            throws Exception {
        return serveur.soumettre(zone, arguments).get(10, TimeUnit.SECONDS);
    }

    @Test
    void unControleEstExecuteParLeWorkerDeSaZone() throws Exception {
        var serveur = serveur(null);
        worker(serveur, null, "w1", "secret-1");
        attendre(() -> serveur.workers("dmz") == 1);
        var resultat = obtenir(serveur, "dmz", List.of(plugin, "bonjour"));
        assertEquals(0, resultat.code());
        assertEquals("OK bonjour", resultat.sortie());
        assertEquals("t=1", resultat.mesures());
        // plus de demandes que de places : toutes finissent par passer
        var attentes = new ArrayList<java.util.concurrent.CompletableFuture<ResultatControle>>();
        for (int i = 0; i < 30; i++) {
            attentes.add(serveur.soumettre("dmz", List.of(plugin, "n" + i)));
        }
        for (var attente : attentes) {
            assertEquals(0, attente.get(10, TimeUnit.SECONDS).code());
        }
    }

    @Test
    void sansWorkerVivantAucunResultatNestInvente() throws Exception {
        var serveur = serveur(null);
        assertNull(obtenir(serveur, "dmz", List.of(plugin)));
        var worker = worker(serveur, null, "w1", "secret-1");
        attendre(() -> serveur.workers("dmz") == 1);
        worker.close();
        attendre(() -> serveur.workers("dmz") == 0);
        assertNull(obtenir(serveur, "dmz", List.of(plugin)));
    }

    @Test
    void laZoneVientDuJetonEtUnMauvaisJetonEstRefuse() throws Exception {
        var serveur = serveur(null);
        worker(serveur, null, "w1", "mauvais");
        worker(serveur, null, "w2", "secret-2");
        attendre(() -> serveur.workers("interne") == 1);
        assertEquals(0, serveur.workers("dmz"));
        assertNull(obtenir(serveur, "dmz", List.of(plugin)));
    }

    @Test
    void leWorkerRefuseUnPluginHorsDeSesRepertoires() throws Exception {
        var serveur = serveur(null);
        worker(serveur, null, "w1", "secret-1");
        attendre(() -> serveur.workers("dmz") == 1);
        var resultat = obtenir(serveur, "dmz", List.of("/bin/id"));
        assertEquals(3, resultat.code());
        assertTrue(resultat.sortie().contains("non autorisé"), resultat.sortie());
    }

    @Test
    void uneLigneDemesureeAvantAuthentificationCoupeLaConnexion() throws Exception {
        var serveur = serveur(null);
        try (var socket = new Socket("127.0.0.1", serveur.port())) {
            socket.setSoTimeout(10_000);
            try {
                socket.getOutputStream().write("x".repeat(2_000_000).getBytes(StandardCharsets.UTF_8));
            } catch (IOException coupe) {
                return;
            }
            try {
                assertEquals(-1, socket.getInputStream().read());
            } catch (java.net.SocketException coupe) {
                // la remise à zéro de la connexion vaut aussi coupure
            }
        }
    }

    @Test
    void unePresentationAuCompteGoutteEstCoupee() throws Exception {
        var serveur = serveur(null);
        try (var socket = new Socket("127.0.0.1", serveur.port())) {
            socket.setSoTimeout(500);
            long debut = System.nanoTime();
            boolean coupee = false;
            while (!coupee && System.nanoTime() - debut < Duration.ofSeconds(12).toNanos()) {
                try {
                    socket.getOutputStream().write('x');
                    coupee = socket.getInputStream().read() < 0;
                } catch (java.net.SocketTimeoutException attente) {
                    Thread.sleep(500);
                } catch (IOException ferme) {
                    coupee = true;
                }
            }
            assertTrue(coupee, "connexion encore ouverte après 12 s");
        }
    }

    @Test
    void sansTlsSeuleLaBoucleLocaleEstPermise() {
        assertThrows(IllegalArgumentException.class, () -> new ServeurWorkers(new InetSocketAddress("0.0.0.0", 0),
                null, List.of(), Duration.ofSeconds(5)));
        assertThrows(IllegalArgumentException.class, () -> new Worker(
                List.of(new InetSocketAddress("192.0.2.1", 7000)), null, "w1", "x", 1, List.of(plugins)));
    }

    @Test
    void avecTlsLeCertificatDuServeurEstVerifie() throws Exception {
        Path magasin = plugins.resolve("serveur.p12");
        Path certificat = plugins.resolve("serveur.pem");
        keytool("-genkeypair", "-keyalg", "EC", "-alias", "g", "-dname", "CN=guetteur", "-ext", "SAN=ip:127.0.0.1",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", magasin.toString(), "-storepass", "essai-essai");
        keytool("-exportcert", "-rfc", "-alias", "g", "-keystore", magasin.toString(), "-storepass", "essai-essai",
                "-file", certificat.toString());
        var serveur = serveur(Tls.serveur(magasin, "essai-essai"));
        worker(serveur, Tls.client(certificat), "w1", "secret-1");
        attendre(() -> serveur.workers("dmz") == 1);
        assertEquals("OK chiffré", obtenir(serveur, "dmz", List.of(plugin, "chiffré")).sortie());

        // un worker qui fait confiance à une autre autorité ne se connecte pas
        Path autre = plugins.resolve("autre.p12");
        Path autreCertificat = plugins.resolve("autre.pem");
        keytool("-genkeypair", "-keyalg", "EC", "-alias", "g", "-dname", "CN=autre", "-ext", "SAN=ip:127.0.0.1",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", autre.toString(), "-storepass", "essai-essai");
        keytool("-exportcert", "-rfc", "-alias", "g", "-keystore", autre.toString(), "-storepass", "essai-essai",
                "-file", autreCertificat.toString());
        worker(serveur, Tls.client(autreCertificat), "w2", "secret-2");
        Thread.sleep(1500);
        assertEquals(0, serveur.workers("interne"));
    }

    /** Un certificat de confiance mais émis pour un autre nom que celui contacté. */
    @Test
    void unCertificatPourUnAutreNomEstRefuse() throws Exception {
        Path magasin = plugins.resolve("nom.p12");
        Path certificat = plugins.resolve("nom.pem");
        keytool("-genkeypair", "-keyalg", "EC", "-alias", "g", "-dname", "CN=ailleurs", "-ext", "SAN=dns:ailleurs.test",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", magasin.toString(), "-storepass", "essai-essai");
        keytool("-exportcert", "-rfc", "-alias", "g", "-keystore", magasin.toString(), "-storepass", "essai-essai",
                "-file", certificat.toString());
        var serveur = serveur(Tls.serveur(magasin, "essai-essai"));
        worker(serveur, Tls.client(certificat), "w1", "secret-1");
        Thread.sleep(1500);
        assertEquals(0, serveur.workers("dmz"));
    }

    private static void keytool(String... arguments) throws Exception {
        var commande = new ArrayList<String>(List.of(System.getProperty("java.home") + "/bin/keytool"));
        commande.addAll(List.of(arguments));
        var processus = new ProcessBuilder(commande).inheritIO().start();
        assertEquals(0, processus.waitFor());
    }
}
