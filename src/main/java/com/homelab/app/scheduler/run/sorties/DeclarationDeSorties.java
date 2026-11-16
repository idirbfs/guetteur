package com.homelab.app.scheduler.run.sorties;

import com.homelab.app.scheduler.VariableService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Déclaration « une ligne par variable » : {@code NOM=source} (chemin JSON pour HTTP et le mapping d'un webhook, colonne
 * pour SQL_SCRIPT). Lignes vides ignorées ; {@code #} en tête = commentaire.
 */
public final class DeclarationDeSorties {

    /** Nombre maximal de variables déclarées. */
    public static final int MAX_VARIABLES = 20;
    /** Longueur maximale du texte de la déclaration. */
    public static final int MAX_TEXTE = 2000;

    private DeclarationDeSorties() {
    }

    /** Déclaration analysée, dans l'ordre ; les problèmes sont dans {@code problemes} (liste vide si valide). */
    public record Resultat(Map<String, String> variables, List<String> problemes) {
    }

    public static Resultat analyser(String texte) {
        Map<String, String> variables = new LinkedHashMap<>();
        List<String> problemes = new ArrayList<>();
        if (texte == null || texte.isBlank()) {
            return new Resultat(variables, problemes);
        }
        if (texte.length() > MAX_TEXTE) {
            problemes.add("La déclaration dépasse " + MAX_TEXTE + " caractères");
            return new Resultat(variables, problemes);
        }
        for (String brute : texte.split("\\R")) {
            String ligne = brute.strip();
            if (ligne.isEmpty() || ligne.startsWith("#")) {
                continue;
            }
            int egal = ligne.indexOf('=');
            if (egal <= 0 || egal == ligne.length() - 1) {
                problemes.add("Ligne invalide (attendu NOM=source) : " + ligne);
                continue;
            }
            String nom = ligne.substring(0, egal).strip();
            String source = ligne.substring(egal + 1).strip();
            String probleme = VariableService.problemeDeNom(nom);
            if (probleme != null) {
                problemes.add(probleme);
            } else if (source.isEmpty()) {
                problemes.add("Source vide pour " + nom);
            } else if (variables.put(nom, source) != null) {
                problemes.add("Variable déclarée deux fois : " + nom);
            }
        }
        if (variables.size() > MAX_VARIABLES) {
            problemes.add("Au plus " + MAX_VARIABLES + " variables par déclaration");
        }
        return new Resultat(variables, problemes);
    }

    /** Premier problème de la déclaration, nul si valide. */
    public static String premierProbleme(String texte) {
        List<String> p = analyser(texte).problemes();
        return p.isEmpty() ? null : p.get(0);
    }
}
