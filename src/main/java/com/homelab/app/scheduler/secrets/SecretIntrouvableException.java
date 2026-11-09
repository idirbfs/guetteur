package com.homelab.app.scheduler.secrets;

/** Référence de secret sans valeur ; le message nomme la référence, jamais une valeur. */
public class SecretIntrouvableException extends RuntimeException {

    public SecretIntrouvableException(String ref) {
        super("Secret introuvable : " + ref);
    }
}
