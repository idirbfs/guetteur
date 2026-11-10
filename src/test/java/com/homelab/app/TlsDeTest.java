package com.homelab.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Certificat TLS de test (CN=localhost, SAN localhost et 127.0.0.1) généré une fois par {@code keytool} :
 * keystore PKCS12 pour le serveur SMTP embarqué (GreenMail le lit par ses propriétés système) et fichier PEM
 * à donner à {@code scheduler.email.ca-file}. Le certificat est valide : aucune validation n'est désactivée.
 */
final class TlsDeTest {

    static final String MOT_DE_PASSE = "changeit";
    private static final Path DOSSIER;
    private static final Path KEYSTORE;
    private static final Path CA_PEM;

    static {
        try {
            DOSSIER = Files.createTempDirectory("smtp-tls-test");
            KEYSTORE = DOSSIER.resolve("serveur.p12");
            CA_PEM = DOSSIER.resolve("ca.pem");
            keytool("-genkeypair", "-alias", "smtp", "-keyalg", "RSA", "-keysize", "2048", "-validity", "30",
                    "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                    "-keystore", KEYSTORE.toString(), "-storepass", MOT_DE_PASSE, "-keypass", MOT_DE_PASSE);
            keytool("-exportcert", "-rfc", "-alias", "smtp", "-keystore", KEYSTORE.toString(),
                    "-storepass", MOT_DE_PASSE, "-file", CA_PEM.toString());
            // lus par GreenMail au démarrage d'un serveur SMTPS
            System.setProperty("greenmail.tls.keystore.file", KEYSTORE.toString());
            System.setProperty("greenmail.tls.keystore.password", MOT_DE_PASSE);
            System.setProperty("greenmail.tls.key.password", MOT_DE_PASSE);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private TlsDeTest() {
    }

    /** Fichier PEM du certificat du serveur de test (à faire accepter par {@code scheduler.email.ca-file}). */
    static Path caPem() {
        return CA_PEM;
    }

    private static void keytool(String... arguments) throws Exception {
        List<String> commande = new java.util.ArrayList<>();
        commande.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        commande.addAll(List.of(arguments));
        Process p = new ProcessBuilder(commande).redirectErrorStream(true).start();
        String sortie = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("keytool a échoué : " + sortie);
        }
    }
}
