package com.homelab.app.scheduler.secrets;

import java.util.function.Function;

/** Référence = nom d'une variable d'environnement du processus (développement, tests). */
public class EnvSecretProvider implements SecretProvider {

    private final Function<String, String> env;

    public EnvSecretProvider() {
        this(System::getenv);
    }

    public EnvSecretProvider(Function<String, String> env) {
        this.env = env;
    }

    @Override
    public String resolve(String ref) {
        String valeur = ref == null ? null : env.apply(ref);
        if (valeur == null) {
            throw new SecretIntrouvableException(ref);
        }
        return valeur;
    }
}
