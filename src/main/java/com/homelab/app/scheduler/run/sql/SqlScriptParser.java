package com.homelab.app.scheduler.run.sql;

import java.util.ArrayList;
import java.util.List;

/**
 * Découpe un script SQL en instructions et repère les liens nommés {@code :NOM}. Les valeurs ne sont
 * JAMAIS substituées dans le texte : chaque lien devient {@code ?}, lié ensuite en paramètre.
 * <p>
 * Séparateur : {@code ;} en fin de ligne. Ignorés (ni séparateur ni lien) : littéraux {@code '…'}
 * ({@code ''} compris), identifiants {@code "…"}, commentaires {@code -- …} et {@code /* … *}{@code /},
 * cast {@code ::}. Un lien est {@code :} suivi de {@code [A-Z_][A-Z0-9_]{0,79}}. Pas de PL/SQL (v1).
 */
public final class SqlScriptParser {

    private SqlScriptParser() {
    }

    public static List<SqlStatement> analyser(String script) {
        List<SqlStatement> resultat = new ArrayList<>();
        if (script == null) {
            return resultat;
        }
        StringBuilder texte = new StringBuilder();
        List<String> params = new ArrayList<>();
        int n = script.length();
        int i = 0;
        while (i < n) {
            char c = script.charAt(i);
            if (c == '\'' || c == '"') {
                i = copierCite(script, i, c, texte);
            } else if (c == '-' && i + 1 < n && script.charAt(i + 1) == '-') {
                int fin = script.indexOf('\n', i);
                fin = fin < 0 ? n : fin;
                texte.append(script, i, fin);
                i = fin;
            } else if (c == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                int fin = script.indexOf("*/", i + 2);
                fin = fin < 0 ? n : fin + 2;
                texte.append(script, i, fin);
                i = fin;
            } else if (c == ':') {
                if (i + 1 < n && script.charAt(i + 1) == ':') {
                    texte.append("::");
                    i += 2;
                } else {
                    int fin = finDuNom(script, i + 1);
                    if (fin > i + 1) {
                        params.add(script.substring(i + 1, fin));
                        texte.append('?');
                        i = fin;
                    } else {
                        texte.append(c);
                        i++;
                    }
                }
            } else if (c == ';' && finDeLigne(script, i + 1)) {
                terminer(resultat, texte, params);
                i++;
            } else {
                texte.append(c);
                i++;
            }
        }
        terminer(resultat, texte, params);
        return resultat;
    }

    /** Copie un littéral ou un identifiant cité (guillemet doublé = échappé) ; renvoie l'index suivant. */
    private static int copierCite(String s, int debut, char guillemet, StringBuilder sortie) {
        int n = s.length();
        int i = debut + 1;
        while (i < n) {
            if (s.charAt(i) == guillemet) {
                if (i + 1 < n && s.charAt(i + 1) == guillemet) {
                    i += 2;
                    continue;
                }
                i++;
                break;
            }
            i++;
        }
        sortie.append(s, debut, i);
        return i;
    }

    /** Fin du nom de lien commençant à {@code debut} (= {@code debut} si ce n'est pas un nom valide). */
    private static int finDuNom(String s, int debut) {
        int n = s.length();
        if (debut >= n || !(s.charAt(debut) == '_' || (s.charAt(debut) >= 'A' && s.charAt(debut) <= 'Z'))) {
            return debut;
        }
        int i = debut + 1;
        while (i < n && i - debut < 80 && (s.charAt(i) == '_'
                || (s.charAt(i) >= 'A' && s.charAt(i) <= 'Z') || (s.charAt(i) >= '0' && s.charAt(i) <= '9'))) {
            i++;
        }
        return i;
    }

    /** Vrai si seuls des espaces séparent {@code debut} de la fin de la ligne (ou du script). */
    private static boolean finDeLigne(String s, int debut) {
        for (int i = debut; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                return true;
            }
            if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    private static void terminer(List<SqlStatement> resultat, StringBuilder texte, List<String> params) {
        String sql = texte.toString().trim();
        if (!sql.isEmpty()) {
            resultat.add(new SqlStatement(sql, List.copyOf(params)));
        }
        texte.setLength(0);
        params.clear();
    }
}
