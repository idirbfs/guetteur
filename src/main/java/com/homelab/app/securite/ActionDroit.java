package com.homelab.app.securite;

public enum ActionDroit {
    READ("Lecture"), WRITE("Écriture"), EXECUTE("Exécution");

    private final String libelle;

    ActionDroit(String libelle) {
        this.libelle = libelle;
    }

    public String libelle() {
        return libelle;
    }
}
