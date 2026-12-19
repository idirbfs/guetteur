package com.homelab.guetteur.export;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Journal des contrôles pour un hyperviseur : une ligne ajoutée à chaque résultat, succès ou échec, SOFT ou HARD, dans
 * {@code <préfixe>-AAAA-MM-JJ.csv} (jour UTC ; un nouveau jour ouvre un nouveau fichier). Les fichiers ne sont jamais
 * réécrits ni purgés. Colonne {@code evenement} :
 * <ul>
 * <li>{@code ALARME} : un état HARD en échec, différent du dernier état HARD ;</li>
 * <li>{@code CONTRE_ALARME} : retour à OK après un état HARD en échec ;</li>
 * <li>{@code CONTROLE} : tout autre résultat (un échec SOFT n'est pas une alarme).</li>
 * </ul>
 */
public class JournalControles implements Traitement.Observateur {

    private static final List<String> ETATS_SERVICE = List.of("OK", "WARNING", "CRITICAL", "UNKNOWN");
    private static final List<String> ETATS_HOTE = List.of("UP", "DOWN", "UNREACHABLE");
    private static final String ENTETE = "horodatage,hote,service,etat,type_etat,tentative,evenement,sortie,mesures,"
            + "duree_controle_s";

    private final Path dossier;
    private final String prefixe;
    private final LongSupplier horloge;
    private String droits = ExportCsv.DROITS_PAR_DEFAUT;

    /** @param horloge secondes epoch UTC */
    public JournalControles(Path dossier, String prefixe, LongSupplier horloge) {
        this.dossier = dossier.toAbsolutePath();
        this.prefixe = prefixe;
        this.horloge = horloge;
    }

    /** @param droits droits POSIX des fichiers créés, par exemple {@code rw-r--r--} */
    public JournalControles avecDroits(String droits) {
        this.droits = droits;
        return this;
    }

    @Override
    public synchronized void apres(Donnees.Surveille cible, Traitement.Transition t) {
        long instant = horloge.getAsLong();
        var l = cible.ligne();
        boolean hote = cible.definition().service() == null;
        var texte = new StringBuilder();
        String fichier = prefixe + "-" + Instant.ofEpochSecond(instant).atZone(ZoneOffset.UTC).toLocalDate() + ".csv";
        Path chemin = dossier.resolve(fichier);
        boolean nouveau = !Files.exists(chemin);
        if (nouveau) {
            texte.append(ENTETE).append('\n');
        }
        champs(texte, Instant.ofEpochSecond(instant).toString(), cible.definition().hote(),
                hote ? "" : cible.definition().service(), nomEtat(hote, t.etat()),
                t.type() == 1 ? "HARD" : "SOFT", t.essai() + "/" + entier(l.get("max_check_attempts")),
                evenement(t), String.valueOf(t.sortie()), l.get("perf_data") == null ? "" : l.get("perf_data").toString(),
                l.get("execution_time") == null ? "" : l.get("execution_time").toString());
        try {
            Files.createDirectories(dossier);
            Files.writeString(chemin, texte, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            if (nouveau) {
                ExportCsv.appliquerDroits(chemin, droits);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("journal des contrôles impossible : " + chemin, e);
        }
    }

    /** ALARME, CONTRE_ALARME ou CONTROLE : le même classement pour tous les exports de contrôles. */
    static String evenement(Traitement.Transition t) {
        if (t.type() == 1 && t.etat() != 0 && (!t.connuAvant() || t.etat() != t.dernierHard())) {
            return "ALARME";
        }
        if (t.etat() == 0 && t.dernierHard() != 0) {
            return "CONTRE_ALARME";
        }
        return "CONTROLE";
    }

    static String nomEtat(boolean hote, int etat) {
        var noms = hote ? ETATS_HOTE : ETATS_SERVICE;
        return noms.get(Math.max(0, Math.min(etat, noms.size() - 1)));
    }

    private static void champs(StringBuilder texte, String... champs) {
        for (int i = 0; i < champs.length; i++) {
            if (i > 0) {
                texte.append(',');
            }
            texte.append(ExportCsv.champ(champs[i]));
        }
        texte.append('\n');
    }

    private static int entier(Object valeur) {
        return valeur instanceof Number n ? n.intValue() : 0;
    }
}
