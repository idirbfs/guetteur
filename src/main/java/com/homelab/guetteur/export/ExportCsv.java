package com.homelab.guetteur.export;

import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Écrit l'état de tous les services dans un fichier CSV (RFC 4180, UTF-8, séparateur virgule, fins de ligne {@code \n}),
 * une ligne par service. Le fichier est réécrit en entier à chaque appel, par un fichier temporaire puis un renommage
 * atomique : un lecteur voit toujours l'ancienne ou la nouvelle version, jamais un fichier à moitié écrit.
 */
public class ExportCsv {

    private static final List<String> ETATS = List.of("OK", "WARNING", "CRITICAL", "UNKNOWN");
    private static final String ENTETE = "exporte_le,hote,service,etat,type_etat,tentative,dernier_controle,"
            + "dernier_changement,sortie,mesures,duree_controle_s,acquitte,en_arret";

    private final Donnees donnees;
    private final Path fichier;
    private final LongSupplier horloge;
    private String droits = DROITS_PAR_DEFAUT;

    /** Droits des fichiers écrits : lisibles de tous, pour un lecteur d'un autre compte (NFS, autre pod). */
    static final String DROITS_PAR_DEFAUT = "rw-r--r--";

    /** @param droits droits POSIX des fichiers écrits, par exemple {@code rw-r--r--} */
    public ExportCsv avecDroits(String droits) {
        this.droits = droits;
        return this;
    }

    /** @param horloge secondes epoch UTC, pour la colonne {@code exporte_le} */
    public ExportCsv(Donnees donnees, Path fichier, LongSupplier horloge) {
        this.donnees = donnees;
        this.fichier = fichier.toAbsolutePath();
        this.horloge = horloge;
    }

    public void ecrire() {
        String exporte = date(horloge.getAsLong());
        var texte = new StringBuilder(ENTETE).append('\n');
        donnees.surveilles().stream().filter(s -> s.definition().service() != null)
                .sorted(Comparator.comparing((Donnees.Surveille s) -> s.definition().hote())
                        .thenComparing(s -> s.definition().service()))
                .forEach(s -> {
                    var l = s.ligne();
                    boolean controle = nombre(l.get("has_been_checked")) == 1;
                    int etat = (int) nombre(l.get("state"));
                    ligne(texte, exporte, s.definition().hote(), s.definition().service(),
                            controle ? ETATS.get(Math.max(0, Math.min(etat, 3))) : "EN_ATTENTE",
                            nombre(l.get("state_type")) == 1 ? "HARD" : "SOFT",
                            (int) nombre(l.get("current_attempt")) + "/" + (int) nombre(l.get("max_check_attempts")),
                            date((long) nombre(l.get("last_check"))), date((long) nombre(l.get("last_state_change"))),
                            texte(l.get("plugin_output")), texte(l.get("perf_data")), texte(l.get("execution_time")),
                            nombre(l.get("acknowledged")) > 0 ? "1" : "0",
                            nombre(l.get("scheduled_downtime_depth")) > 0 ? "1" : "0");
                });
        try {
            Files.createDirectories(fichier.getParent());
            Path temporaire = Files.createTempFile(fichier.getParent(), "." + fichier.getFileName() + ".", ".tmp");
            try {
                Files.writeString(temporaire, texte, StandardCharsets.UTF_8);
                appliquerDroits(temporaire, droits);
                Files.move(temporaire, fichier, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporaire);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("export CSV impossible : " + fichier, e);
        }
    }

    /** createTempFile crée en 0600 : un lecteur d'un autre compte (le NFS, un autre pod) ne pourrait pas lire le fichier. */
    static void appliquerDroits(Path chemin, String droits) throws IOException {
        try {
            Files.setPosixFilePermissions(chemin, PosixFilePermissions.fromString(droits));
        } catch (UnsupportedOperationException e) {
            // système de fichiers sans droits POSIX : rien à régler
        }
    }

    private static void ligne(StringBuilder texte, String... champs) {
        for (int i = 0; i < champs.length; i++) {
            if (i > 0) {
                texte.append(',');
            }
            texte.append(champ(champs[i]));
        }
        texte.append('\n');
    }

    static String champ(String valeur) {
        if (valeur.indexOf(',') < 0 && valeur.indexOf('"') < 0 && valeur.indexOf('\n') < 0 && valeur.indexOf('\r') < 0) {
            return valeur;
        }
        return '"' + valeur.replace("\"", "\"\"") + '"';
    }

    private static double nombre(Object valeur) {
        return valeur instanceof Number n ? n.doubleValue() : 0;
    }

    private static String texte(Object valeur) {
        return valeur == null ? "" : String.valueOf(valeur);
    }

    private static String date(long secondes) {
        return secondes <= 0 ? "" : Instant.ofEpochSecond(secondes).toString();
    }
}
