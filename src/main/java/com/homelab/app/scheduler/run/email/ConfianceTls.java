package com.homelab.app.scheduler.run.email;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;

/**
 * Confiance TLS des connexions SMTP : les autorités du JVM, auxquelles s'ajoutent (facultatif) les certificats d'un
 * fichier PEM {@code scheduler.email.ca-file} (autorité interne ou mkcert). La validation du certificat et du nom
 * d'hôte reste TOUJOURS active : ce fichier n'élargit que la liste des autorités reconnues.
 */
public final class ConfianceTls {

    private ConfianceTls() {
    }

    /**
     * Fabrique de sockets TLS : celle du JVM sans fichier, sinon celle qui fait aussi confiance aux certificats du
     * fichier PEM.
     *
     * @throws IllegalStateException si le fichier est illisible ou ne contient aucun certificat
     */
    public static SSLSocketFactory fabrique(String fichierCa) {
        if (fichierCa == null || fichierCa.isBlank()) {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
        try {
            KeyStore magasin = KeyStore.getInstance(KeyStore.getDefaultType());
            magasin.load(null, null);
            int n = 0;
            TrustManagerFactory jvm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            jvm.init((KeyStore) null);
            for (TrustManager tm : jvm.getTrustManagers()) {
                if (tm instanceof X509TrustManager x509) {
                    for (X509Certificate autorite : x509.getAcceptedIssuers()) {
                        magasin.setCertificateEntry("jvm-" + n++, autorite);
                    }
                }
            }
            Collection<? extends Certificate> ajoutes;
            try (InputStream in = Files.newInputStream(Path.of(fichierCa))) {
                ajoutes = CertificateFactory.getInstance("X.509").generateCertificates(in);
            }
            if (ajoutes.isEmpty()) {
                throw new IllegalStateException("aucun certificat dans le fichier");
            }
            for (Certificate c : ajoutes) {
                magasin.setCertificateEntry("ca-" + n++, c);
            }
            TrustManagerFactory fabrique = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            fabrique.init(magasin);
            SSLContext contexte = SSLContext.getInstance("TLS");
            contexte.init(null, fabrique.getTrustManagers(), null);
            return contexte.getSocketFactory();
        } catch (Exception e) {
            throw new IllegalStateException("scheduler.email.ca-file illisible ou invalide (" + fichierCa + ") : "
                    + e.getMessage(), e);
        }
    }
}
