package com.homelab.guetteur.versionnee;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Un fichier {@code .cfg} découpé en objets et en ressources {@code $USERn$}, tel qu'il est enregistré en base. La grammaire
 * est celle de {@code ChargeurConfiguration} ; les noms de directives ne sont pas validés ici (le chargeur le fera).
 */
public record FichierDecoupe(List<ObjetCfg> objets, Map<String, String> ressources) {

    public record ObjetCfg(String type, Map<String, String> directives) {
    }

    private static final Pattern DEFINITION = Pattern.compile("define\\s+(\\w+)\\s*\\{");
    private static final Pattern RESSOURCE = Pattern.compile("(\\$USER\\d+\\$)\\s*=\\s*(.*)");

    public static FichierDecoupe decouper(String texte) {
        var objets = new ArrayList<ObjetCfg>();
        var ressources = new LinkedHashMap<String, String>();
        ObjetCfg courant = null;
        int numero = 0;
        for (String brute : texte.split("\r\n|\r|\n")) {
            numero++;
            String ligne = ChargeurConfiguration.nettoyer(brute);
            if (ligne.isEmpty()) {
                continue;
            }
            if (courant == null) {
                courant = ouvrir(ligne, numero, ressources);
            } else if ("}".equals(ligne)) {
                objets.add(courant);
                courant = null;
            } else {
                String[] mots = ligne.split("\\s+", 2);
                courant.directives().put(mots[0], mots.length > 1 ? mots[1].strip() : "");
            }
        }
        if (courant != null) {
            throw new ErreurConfiguration("définition non fermée : " + courant.type());
        }
        return new FichierDecoupe(List.copyOf(objets), java.util.Collections.unmodifiableMap(ressources));
    }

    /** Hors d'un objet : une ressource (rendue : {@code null}, ajoutée à {@code ressources}) ou le début d'un {@code define}. */
    private static ObjetCfg ouvrir(String ligne, int numero, Map<String, String> ressources) {
        var ressource = RESSOURCE.matcher(ligne);
        if (ressource.matches()) {
            ressources.put(ressource.group(1), ressource.group(2).strip());
            return null;
        }
        var definition = DEFINITION.matcher(ligne);
        if (definition.matches()) {
            return new ObjetCfg(definition.group(1), new LinkedHashMap<>());
        }
        throw new ErreurConfiguration("ligne " + numero + " : non pris en charge : " + ligne);
    }

    /** Le fichier canonique que lit {@code ChargeurConfiguration}. */
    public String regenerer() {
        var sortie = new StringBuilder();
        for (ObjetCfg objet : objets) {
            sortie.append("define ").append(objet.type()).append(" {\n");
            objet.directives().forEach((nom, valeur) -> {
                sortie.append("    ").append(nom);
                if (!valeur.isEmpty()) {
                    sortie.append(' ').append(valeur);
                }
                sortie.append('\n');
            });
            sortie.append("}\n");
        }
        ressources.forEach((nom, valeur) -> sortie.append(nom).append('=').append(valeur).append('\n'));
        return sortie.toString();
    }
}
