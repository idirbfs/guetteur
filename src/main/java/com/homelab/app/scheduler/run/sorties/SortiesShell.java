package com.homelab.app.scheduler.run.sorties;

import com.homelab.app.scheduler.VariableService;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Lecture des sorties d'un job SHELL : lignes {@code ##sortie NOM=valeur} de stdout, ou {@code NOM=valeur} du fichier dédié. */
public final class SortiesShell {

    /** Variable d'environnement donnant le chemin du fichier de sorties. */
    public static final String VARIABLE_FICHIER = "APP0000_SORTIES";
    /** Nombre maximal de sorties par run. */
    public static final int MAX_SORTIES = 50;
    /** Longueur maximale d'une valeur de sortie (le reste est coupé). */
    public static final int MAX_VALEUR = 1000;
    /** Taille maximale lue dans le fichier de sorties (octets). */
    public static final int MAX_FICHIER = 64 * 1024;

    private static final Pattern STDOUT = Pattern.compile("^##sortie\\s+([A-Z_][A-Z0-9_]{0,79})=(.*)$");
    private static final Pattern FICHIER = Pattern.compile("^([A-Z_][A-Z0-9_]{0,79})=(.*)$");

    private SortiesShell() {
    }

    /**
     * @param tronque vrai si le texte est un tampon coupé : sa dernière ligne, peut-être incomplète, est ignorée
     */
    public static Map<String, String> depuisStdout(String sortie, boolean tronque) {
        return lire(sortie, STDOUT, tronque);
    }

    public static Map<String, String> depuisFichier(String contenu) {
        return lire(contenu, FICHIER, false);
    }

    /** Fusion : le fichier l'emporte sur stdout à nom égal. */
    public static Map<String, String> fusion(Map<String, String> stdout, Map<String, String> fichier) {
        Map<String, String> r = new LinkedHashMap<>(stdout);
        r.putAll(fichier);
        return r;
    }

    private static Map<String, String> lire(String texte, Pattern motif, boolean tronque) {
        Map<String, String> sorties = new LinkedHashMap<>();
        if (texte == null || texte.isEmpty()) {
            return sorties;
        }
        String[] lignes = texte.split("\\R", -1);
        int n = tronque ? lignes.length - 1 : lignes.length;
        for (int i = 0; i < n && sorties.size() < MAX_SORTIES; i++) {
            Matcher m = motif.matcher(lignes[i].stripTrailing());
            if (m.matches() && VariableService.problemeDeNom(m.group(1)) == null) {
                sorties.put(m.group(1), borner(m.group(2)));
            }
        }
        return sorties;
    }

    public static String borner(String valeur) {
        return valeur.length() <= MAX_VALEUR ? valeur : valeur.substring(0, MAX_VALEUR);
    }
}
