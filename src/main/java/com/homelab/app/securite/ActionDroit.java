package com.homelab.app.securite;

public enum ActionDroit {
    READ("Lecture"), WRITE("Écriture"), EXECUTE("Exécution"),
    /**
     * Écrire du code exécutable (jobs SHELL, SSH, SQL_SCRIPT, AGENT, K8S_JOB) : droit distinct de {@code WRITE}, exigé EN PLUS
     * de {@code JOB:WRITE}. Il n'entraîne pas {@code READ} (il ne s'utilise qu'avec {@code JOB:WRITE}).
     */
    EXECUTE_CODE("Écriture de code exécutable");

    private final String libelle;

    ActionDroit(String libelle) {
        this.libelle = libelle;
    }

    public String libelle() {
        return libelle;
    }
}
