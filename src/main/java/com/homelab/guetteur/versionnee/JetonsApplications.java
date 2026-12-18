package com.homelab.guetteur.versionnee;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import com.homelab.guetteur.distant.Jeton;

/** Les jetons des applications qui publient : une empreinte SHA-256 par application, le jeton lui-même n'est pas gardé. */
public class JetonsApplications {

    private final Map<String, String> empreintes;

    /** @param empreintes application vers empreinte SHA-256 (64 hexadécimaux minuscules) de son jeton */
    public JetonsApplications(Map<String, String> empreintes) {
        this.empreintes = Map.copyOf(empreintes);
    }

    /** Fichier : une ligne {@code application;empreinte} par application ; {@code #} commente. */
    public static JetonsApplications lire(Path fichier) {
        var empreintes = new LinkedHashMap<String, String>();
        try {
            for (String brute : Files.readAllLines(fichier)) {
                String ligne = brute.strip();
                if (ligne.isEmpty() || ligne.startsWith("#")) {
                    continue;
                }
                String[] champs = ligne.split(";");
                if (champs.length != 2 || champs[0].isBlank() || !champs[1].matches("[0-9a-f]{64}")) {
                    throw new IllegalArgumentException("jeton d'application illisible (application;empreinte) : "
                            + champs[0]);
                }
                empreintes.put(champs[0], champs[1]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("fichier des jetons d'application illisible : " + fichier, e);
        }
        return new JetonsApplications(empreintes);
    }

    /** L'application à qui appartient ce jeton ; la comparaison ne s'arrête pas au premier trouvé. */
    public Optional<String> application(String jeton) {
        if (jeton == null || jeton.isEmpty()) {
            return Optional.empty();
        }
        byte[] vue = Jeton.empreinte(jeton).getBytes(StandardCharsets.US_ASCII);
        String trouvee = null;
        for (var e : empreintes.entrySet()) {
            if (MessageDigest.isEqual(vue, e.getValue().getBytes(StandardCharsets.US_ASCII))) {
                trouvee = e.getKey();
            }
        }
        return Optional.ofNullable(trouvee);
    }

    public boolean accepte(String application, String jeton) {
        return application(jeton).filter(application::equals).isPresent();
    }
}
