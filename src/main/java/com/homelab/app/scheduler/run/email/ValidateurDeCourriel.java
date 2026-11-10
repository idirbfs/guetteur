package com.homelab.app.scheduler.run.email;

import java.util.regex.Pattern;

/**
 * Règles strictes des adresses et des en-têtes d'un courrier. Pure et sans état : sert à la validation des
 * options d'une connexion SMTP (adresse d'expéditeur) et à celle de chaque courrier envoyé par un job EMAIL.
 *
 * <p>Une adresse est une adresse NUE {@code local@domaine} (ASCII, sans nom d'affichage ni liste) : les
 * séparateurs, espaces et caractères de contrôle qui permettraient d'ajouter un destinataire ou un en-tête sont
 * refusés. Un caractère de contrôle n'est jamais « nettoyé » : la valeur est refusée.
 */
public final class ValidateurDeCourriel {

    /** Longueur maximale d'une adresse (RFC 5321). */
    public static final int ADRESSE_MAX = 254;

    private static final int LOCAL_MAX = 64;
    private static final int ETIQUETTE_MAX = 63;
    private static final Pattern PARTIE_LOCALE =
            Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*");
    private static final Pattern ETIQUETTE = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?");

    private ValidateurDeCourriel() {
    }

    /** Message du problème de l'adresse, nul si elle est valide. Ne reprend jamais de caractère de contrôle. */
    public static String problemeDAdresse(String adresse) {
        if (adresse == null || adresse.isBlank()) {
            return "Adresse vide";
        }
        if (contientCaractereDeControle(adresse)) {
            return "Adresse refusée : elle contient un caractère de contrôle (saut de ligne, NUL…)";
        }
        if (adresse.length() > ADRESSE_MAX) {
            return "Adresse trop longue (maximum " + ADRESSE_MAX + " caractères)";
        }
        int arobase = adresse.indexOf('@');
        if (arobase <= 0 || arobase != adresse.lastIndexOf('@') || arobase == adresse.length() - 1) {
            return invalide(adresse);
        }
        String local = adresse.substring(0, arobase);
        String domaine = adresse.substring(arobase + 1);
        if (local.length() > LOCAL_MAX || !PARTIE_LOCALE.matcher(local).matches()) {
            return invalide(adresse);
        }
        for (String etiquette : domaine.split("\\.", -1)) {
            if (etiquette.length() > ETIQUETTE_MAX || !ETIQUETTE.matcher(etiquette).matches()) {
                return invalide(adresse);
            }
        }
        return null;
    }

    /**
     * Message du problème d'une valeur d'en-tête (sujet…), nul si elle est acceptable : aucun caractère de
     * contrôle (CR, LF, NUL…) ; la tabulation reste permise.
     */
    public static String problemeDEnTete(String champ, String valeur) {
        if (valeur != null && contientCaractereDeControle(valeur)) {
            return "Le champ « " + champ + " » ne doit contenir aucun caractère de contrôle (saut de ligne, NUL…)";
        }
        return null;
    }

    /** Vrai pour CR, LF, NUL et les autres contrôles C0/C1, DEL, séparateurs de ligne et de paragraphe Unicode. */
    static boolean contientCaractereDeControle(String texte) {
        for (int i = 0; i < texte.length(); i++) {
            char c = texte.charAt(i);
            if ((c < 0x20 && c != '\t') || (c >= 0x7f && c <= 0x9f) || c == ' ' || c == ' ') {
                return true;
            }
        }
        return false;
    }

    private static String invalide(String adresse) {
        return "Adresse invalide : « " + abreger(adresse) + " » (forme attendue : nom@domaine, sans nom d'affichage)";
    }

    private static String abreger(String texte) {
        return texte.length() <= 60 ? texte : texte.substring(0, 60) + "…";
    }
}
