package com.homelab.app.securite;

import com.homelab.app.web.RequeteInvalide;
import java.util.regex.Pattern;

/**
 * Droit sous forme de code : {@code <portée>:<TYPE>:<ACTION>}. La portée est :
 * <ul>
 *   <li>{@code GLOBAL} (champ {@code portee} nul) ;</li>
 *   <li>{@code ENV:<code de l'environnement>} : toutes les applications (chaînes) de l'environnement, présentes et futures ;</li>
 *   <li>{@code APP:<id de la chaîne>} : une application seule (identifiant stable, l'interface affiche le nom).</li>
 * </ul>
 * Toute autre portée (ancien regroupement supprimé) est refusée par {@link #parse}.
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

    public boolean global() {
        return portee == null;
    }

    public boolean deEnvironnement() {
        return portee != null && portee.startsWith(PREFIXE_ENVIRONNEMENT);
    }

    public boolean deApplication() {
        return portee != null && portee.startsWith(PREFIXE_APPLICATION);
    }

    public String code() {
        return (portee == null ? GLOBAL : portee) + ":" + type + ":" + action;
    }

    public static CodeDroit parse(String code) {
        String[] p = code == null ? new String[0] : code.split(":", -1);
        try {
            if (p.length == 3 && GLOBAL.equals(p[0])) {
                return new CodeDroit(null, TypeDroit.valueOf(p[1]), ActionDroit.valueOf(p[2]));
            }
            if (p.length == 4 && (PREFIXE_ENVIRONNEMENT.equals(p[0] + ":") || PREFIXE_APPLICATION.equals(p[0] + ":"))
                    && !p[1].isBlank()) {
                String portee = p[0] + ":" + p[1];
                if (portee.startsWith(PREFIXE_ENVIRONNEMENT) ? !codeEnvironnementValide(p[1]) : !p[1].matches("[0-9]{1,18}")) {
                    throw new RequeteInvalide(code);
                }
                return new CodeDroit(portee, TypeDroit.valueOf(p[2]), ActionDroit.valueOf(p[3]));
            }
        } catch (IllegalArgumentException e) {
            throw new RequeteInvalide("Code de droit invalide : " + code, e);
        }
        throw new RequeteInvalide("Code de droit invalide : " + code);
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
        return base + " de " + portee; // jamais atteint pour un code issu de parse
    }
}
