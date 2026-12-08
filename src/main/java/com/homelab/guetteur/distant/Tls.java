package com.homelab.guetteur.distant;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

public final class Tls {

    private Tls() {
    }

    /** Côté serveur : magasin PKCS12 avec la clé et son certificat. */
    public static SSLContext serveur(Path magasin, String motDePasse) {
        try (InputStream flux = Files.newInputStream(magasin)) {
            var cles = KeyStore.getInstance("PKCS12");
            cles.load(flux, motDePasse.toCharArray());
            var gestion = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            gestion.init(cles, motDePasse.toCharArray());
            var contexte = SSLContext.getInstance("TLSv1.3");
            contexte.init(gestion.getKeyManagers(), null, null);
            return contexte;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("certificat du serveur illisible : " + magasin, e);
        }
    }

    /** Côté worker : seul le certificat (ou l'autorité) donné en PEM est accepté. */
    public static SSLContext client(Path certificat) {
        try (InputStream flux = Files.newInputStream(certificat)) {
            var confiance = KeyStore.getInstance("PKCS12");
            confiance.load(null);
            int i = 0;
            for (var c : CertificateFactory.getInstance("X.509").generateCertificates(flux)) {
                confiance.setCertificateEntry("ac" + i++, c);
            }
            var gestion = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            gestion.init(confiance);
            var contexte = SSLContext.getInstance("TLSv1.3");
            contexte.init(null, gestion.getTrustManagers(), null);
            return contexte;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("certificat de confiance illisible : " + certificat, e);
        }
    }
}
