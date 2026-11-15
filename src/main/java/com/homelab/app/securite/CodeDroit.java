package com.homelab.app.securite;

/** Droit sous forme de code : {@code <APPLICATION>:<TYPE>:<ACTION>} ou {@code GLOBAL:<TYPE>:<ACTION>}. */
public record CodeDroit(String application /* null = GLOBAL */, TypeDroit type, ActionDroit action) {

    public static final String GLOBAL = "GLOBAL";

    public String code() {
        return (application == null ? GLOBAL : application) + ":" + type + ":" + action;
    }

    public static CodeDroit parse(String code) {
        String[] p = code == null ? new String[0] : code.split(":");
        if (p.length != 3 || p[0].isBlank()) {
            throw new IllegalArgumentException("Code de droit invalide : " + code);
        }
        try {
            return new CodeDroit(GLOBAL.equals(p[0]) ? null : p[0], TypeDroit.valueOf(p[1]), ActionDroit.valueOf(p[2]));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Code de droit invalide : " + code, e);
        }
    }

    public String libelle() {
        String base = action.libelle() + " " + type.complement();
        return application == null ? base : base + " de " + application;
    }
}
