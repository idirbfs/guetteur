package com.homelab.app.scheduler.secrets;

import com.homelab.app.web.RequeteInvalide;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.function.Function;

/**
 * Référence = {@code nomDuSecret/clé} d'un Secret Kubernetes du namespace de l'ordonnanceur. Lu à chaque
 * résolution (pas de cache) : un secret renouvelé est pris en compte au run suivant.
 */
public class K8sSecretProvider implements SecretProvider {

    /** Lit le champ {@code data} (valeurs base64) du Secret nommé ; {@code null} s'il n'existe pas. */
    private final Function<String, Map<String, String>> lecteur;

    public K8sSecretProvider(Function<String, Map<String, String>> lecteur) {
        this.lecteur = lecteur;
    }

    @Override
    public String resolve(String ref) {
        int barre = ref == null ? -1 : ref.indexOf('/');
        if (barre <= 0 || barre == ref.length() - 1) {
            throw new RequeteInvalide("Référence de secret Kubernetes invalide (attendu nom/clé) : " + ref);
        }
        Map<String, String> data = lecteur.apply(ref.substring(0, barre));
        String encode = data == null ? null : data.get(ref.substring(barre + 1));
        if (encode == null) {
            throw new SecretIntrouvableException(ref);
        }
        return new String(Base64.getDecoder().decode(encode), StandardCharsets.UTF_8);
    }
}
