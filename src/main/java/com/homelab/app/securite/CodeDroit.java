package com.homelab.app.securite;

import java.util.regex.Pattern;

/**
 * Droit sous forme de code : {@code <portée>:<TYPE>:<ACTION>}. La portée est :
 * <ul>
 *   <li>{@code GLOBAL} (champ {@code portee} nul) ;</li>
 *   <li>{@code ENV:<code de l'environnement>} : toutes les applications (chaînes) de l'environnement, présentes et futures ;</li>
 *   <li>{@code APP:<id de la chaîne>} : une application seule (identifiant stable, l'interface affiche le nom) ;</li>
 *   <li>le code de l'ancien regroupement (table {@code application}), conservé tel quel : il ne contient jamais ':'.</li>
 * </ul>
 * Les préfixes {@code ENV:} et {@code APP:} contiennent un ':' : un code d'ancien regroupement ne peut donc jamais les imiter.
 */
public record CodeDroit(String portee /* null = GLOBAL */, TypeDroit type, ActionDroit action) {

    public static final String GLOBAL = "GLOBAL";
    public static final String PREFIXE_ENVIRONNEMENT = "ENV:";
    public static final String PREFIXE_APPLICATION = "APP:";

    /** Code d'environnement admis dans une portée (32 caractères au plus, comme la colonne). */
    public static final Pattern CODE_ENVIRONNEMENT = Pattern.compile("[A-Z0-9_-]{1,32}");

    public static String porteeEnvironnement(String codeEnvironnement) {
        return PREFIXE_ENVIRONNEMENT + codeEnvironnement;
    }

    public static String porteeApplication(Long idChaine) {
        return PREFIXE_APPLICATION + idChaine;
    }

    public static boolean codeEnvironnementValide(String code) {
        return code != null && CODE_ENVIRONNEMENT.matcher(code).matches();
    }

    /** Ancien nom de {@link #portee()} (code de l'ancien regroupement avant les droits d'environnement). */
    public String application() {
        return portee;
    }

    public boolean global() {
        return portee == null;
    }

    public boolean deEnvironnement() {
        return portee != null && portee.startsWith(PREFIXE_ENVIRONNEMENT);
    }

    public boolean deApplication() {
        return portee != null && portee.startsWith(PREFIXE_APPLICATION);
    }

    /** Portée de l'ancien regroupement (ni globale, ni d'environnement, ni d'application). */
    public boolean ancienne() {
        return portee != null && !deEnvironnement() && !deApplication();
    }

    public String code() {
        return (portee == null ? GLOBAL : portee) + ":" + type + ":" + action;
    }

    public static CodeDroit parse(String code) {
        String[] p = code == null ? new String[0] : code.split(":", -1);
        try {
            if (p.length == 3 && !p[0].isBlank()) {
                return new CodeDroit(GLOBAL.equals(p[0]) ? null : p[0], TypeDroit.valueOf(p[1]), ActionDroit.valueOf(p[2]));
            }
            if (p.length == 4 && (PREFIXE_ENVIRONNEMENT.equals(p[0] + ":") || PREFIXE_APPLICATION.equals(p[0] + ":"))
                    && !p[1].isBlank()) {
                String portee = p[0] + ":" + p[1];
                if (portee.startsWith(PREFIXE_ENVIRONNEMENT) ? !codeEnvironnementValide(p[1]) : !p[1].matches("[0-9]{1,18}")) {
                    throw new IllegalArgumentException(code);
                }
                return new CodeDroit(portee, TypeDroit.valueOf(p[2]), ActionDroit.valueOf(p[3]));
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Code de droit invalide : " + code, e);
        }
        throw new IllegalArgumentException("Code de droit invalide : " + code);
    }

    public String libelle() {
        String base = action.libelle() + " " + type.complement();
        if (portee == null) {
            return base;
        }
        if (deEnvironnement()) {
            return base + " de l'environnement " + portee.substring(PREFIXE_ENVIRONNEMENT.length());
        }
        if (deApplication()) {
            return base + " de l'application " + portee.substring(PREFIXE_APPLICATION.length());
        }
        return base + " de " + portee;
    }
}
