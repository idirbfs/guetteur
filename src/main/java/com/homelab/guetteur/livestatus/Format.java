package com.homelab.guetteur.livestatus;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

public final class Format {

    private Format() {
    }

    public static byte[] corps(Resultat resultat, String format, boolean avecColonnes) {
        List<List<?>> lignes = new ArrayList<>();
        if (avecColonnes) {
            lignes.add(resultat.colonnes());
        }
        lignes.addAll(resultat.lignes());
        String texte = switch (format) {
            case "json" -> JsonMapper.shared().writeValueAsString(lignes) + "\n";
            case "csv" -> lignes.stream()
                    .map(l -> l.stream().map(Format::csv).collect(Collectors.joining(";")) + "\n")
                    .collect(Collectors.joining());
            default -> throw new ErreurLql(400, "format inconnu : " + format);
        };
        return texte.getBytes(StandardCharsets.UTF_8);
    }

    private static String csv(Object valeur) {
        return valeur instanceof Collection<?> c ? c.stream().map(String::valueOf).collect(Collectors.joining(","))
                : String.valueOf(valeur).replace('\n', ' ');
    }

    /** {@code fixed16} : « code longueur\n » sur 16 octets, la longueur du corps étant comptée en octets. */
    public static byte[] ecrire(int code, byte[] corps, boolean fixed16) {
        var sortie = new ByteArrayOutputStream(corps.length + 16);
        if (fixed16) {
            sortie.writeBytes(String.format("%3d %11d\n", code, corps.length).getBytes(StandardCharsets.US_ASCII));
        }
        sortie.writeBytes(corps);
        return sortie.toByteArray();
    }
}
