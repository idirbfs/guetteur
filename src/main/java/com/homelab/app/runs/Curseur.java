package com.homelab.app.runs;

import com.homelab.app.web.RequeteInvalide;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Curseur opaque de la liste des runs : clé de tri de la dernière ligne rendue + identifiant (le tri est toujours
 * décroissant sur (clé, id)). Encodé en Base64 URL ; le front le rend tel quel.
 */
public record Curseur(String tri, String cle, long id) {

    public String encoder() {
        String brut = tri + "|" + cle + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(brut.getBytes(StandardCharsets.UTF_8));
    }

    /** {@link IllegalArgumentException} (400) si le curseur est mal formé ou issu d'un autre tri. */
    public static Curseur decoder(String texte, String triAttendu) {
        try {
            String brut = new String(Base64.getUrlDecoder().decode(texte), StandardCharsets.UTF_8);
            String[] morceaux = brut.split("\\|", 3);
            if (morceaux.length != 3 || !morceaux[0].equals(triAttendu)) {
                throw new IllegalArgumentException();
            }
            return new Curseur(morceaux[0], morceaux[1], Long.parseLong(morceaux[2]));
        } catch (IllegalArgumentException e) {
            throw new RequeteInvalide("« curseur » invalide");
        }
    }
}
