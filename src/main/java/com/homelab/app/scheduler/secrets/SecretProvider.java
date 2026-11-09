package com.homelab.app.scheduler.secrets;

/** Lit la valeur d'un secret à partir de sa référence ; la valeur n'est jamais conservée ni journalisée. */
public interface SecretProvider {

    /** @throws SecretIntrouvableException si la référence ne désigne aucun secret */
    String resolve(String ref);
}
