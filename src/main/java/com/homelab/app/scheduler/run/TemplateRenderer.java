package com.homelab.app.scheduler.run;

import com.fasterxml.jackson.core.io.JsonStringEncoder;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rendu des payloads HTTP et K8S_JOB : remplace {@code {{NOM}}} (espaces tolérés : {@code {{ NOM }}})
 * par la valeur de la variable. Classe pure, sans état.
 *
 * <p>Règles :
 * <ul>
 *   <li>seuls les noms de variable valides ({@code [A-Za-z_][A-Za-z0-9_]*}) sont des marqueurs ;
 *       un {@code {{...}}} d'une autre forme (gabarit tiers, {@code {{}}}) est laissé intact ;</li>
 *   <li>marqueur dont la variable n'existe pas : {@link UnknownVariableException} ;</li>
 *   <li>rendu en une passe : une valeur contenant elle-même {@code {{X}}} n'est pas re-rendue ;</li>
 *   <li><b>payload JSON</b> (premier caractère non blanc {@code {} — mais pas {@code {{} — ou {@code [}) :
 *       un marqueur situé <i>à l'intérieur d'une chaîne JSON</i> reçoit la valeur échappée comme
 *       fragment de chaîne JSON (guillemets, antislash, sauts de ligne… échappés, sans guillemets
 *       autour), le payload reste donc du JSON valide quelle que soit la valeur. Un marqueur hors
 *       chaîne (ex. {@code "n": {{N}}}) est substitué tel quel : à l'auteur d'y mettre un nombre,
 *       un booléen ou du JSON valide ;</li>
 *   <li><b>payload non JSON</b> (URL simple) : substitution brute, l'encodage URL est à la charge
 *       de l'auteur.</li>
 * </ul>
 * Un seul niveau d'échappement est appliqué : un JSON imbriqué <i>dans une chaîne</i> du payload
 * (ex. {@code "body":"{\"m\":\"{{X}}\"}"}) n'est pas protégé ; utiliser un objet JSON pour le corps.
 */
public class TemplateRenderer {

    private static final Pattern MARQUEUR = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}");

    public String render(String payload, Map<String, String> vars) {
        if (payload == null || !payload.contains("{{")) {
            return payload;
        }
        boolean json = estJson(payload);
        Matcher m = MARQUEUR.matcher(payload);
        StringBuilder out = new StringBuilder(payload.length() + 32);
        boolean dansChaine = false;
        int n = payload.length();
        int i = 0;
        while (i < n) {
            char c = payload.charAt(i);
            if (c == '{' && payload.startsWith("{{", i)) {
                m.region(i, n);
                if (m.lookingAt()) {
                    String nom = m.group(1);
                    String valeur = vars.get(nom);
                    if (valeur == null) {
                        throw new UnknownVariableException(nom);
                    }
                    out.append(json && dansChaine ? echapperJson(valeur) : valeur);
                    i = m.end();
                    continue;
                }
            }
            if (json) {
                if (dansChaine && c == '\\' && i + 1 < n) {
                    out.append(c).append(payload.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    dansChaine = !dansChaine;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * Noms des variables référencées par le payload ({@code {{NOM}}} valides), sans les rendre : permet à un
     * exécuteur de refuser, avant tout rendu, l'usage d'une variable secrète.
     */
    public static java.util.Set<String> nomsDeVariables(String payload) {
        java.util.Set<String> noms = new java.util.LinkedHashSet<>();
        if (payload != null) {
            Matcher m = MARQUEUR.matcher(payload);
            while (m.find()) {
                noms.add(m.group(1));
            }
        }
        return noms;
    }

    private static boolean estJson(String payload) {
        String t = payload.stripLeading();
        return t.startsWith("[") || (t.startsWith("{") && !t.startsWith("{{"));
    }

    /** Échappe une valeur comme contenu de chaîne JSON (sans les guillemets englobants). */
    public static String echapperJson(String valeur) {
        return new String(JsonStringEncoder.getInstance().quoteAsString(valeur));
    }
}
