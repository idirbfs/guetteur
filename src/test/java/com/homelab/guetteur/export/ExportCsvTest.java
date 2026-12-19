package com.homelab.guetteur.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportCsvTest {

    private static final String ENTETE = "exporte_le,hote,service,etat,type_etat,tentative,dernier_controle,"
            + "dernier_changement,sortie,mesures,duree_controle_s,acquitte,en_arret";

    @TempDir
    Path configuration;

    @TempDir
    Path sortie;

    private Donnees donnees;
    private ExportCsv export;

    @BeforeEach
    void preparer() throws IOException {
        Files.writeString(configuration.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name alpha
                    check_command c
                }
                define service {
                    host_name alpha
                    service_description Charge
                    check_command c
                    max_check_attempts 3
                }
                define service {
                    host_name alpha
                    service_description Disque, /
                    check_command c
                }
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(configuration));
        export = new ExportCsv(donnees, sortie.resolve("services.csv"), () -> 1_800_000_000L);
    }

    private List<String> lignes() throws IOException {
        return Files.readAllLines(sortie.resolve("services.csv"), StandardCharsets.UTF_8);
    }

    private void maj(String service, Map<String, Object> valeurs) {
        donnees.trouver("alpha", service).orElseThrow().ligne().maj(valeurs);
    }

    @Test
    void l_enteteEtUneLigneParServiceSansLesHotes() throws IOException {
        export.ecrire();
        var l = lignes();
        assertEquals(ENTETE, l.get(0));
        assertEquals(3, l.size(), "en-tête et deux services, pas l'hôte");
        assertTrue(l.stream().skip(1).allMatch(x -> x.contains(",alpha,")));
    }

    @Test
    void unServiceControleSeDecritAvecSonEtatSaSortieEtSesMesures() throws IOException {
        maj("Charge", Map.of("has_been_checked", 1, "state", 2, "state_type", 1, "current_attempt", 3,
                "plugin_output", "CRITICAL - charge 9", "perf_data", "load1=9;4;8", "last_check", 1_799_999_990L,
                "last_state_change", 1_799_990_000L, "execution_time", 0.25));
        export.ecrire();
        var ligne = lignes().stream().filter(x -> x.contains(",Charge,")).findFirst().orElseThrow();
        assertEquals("2027-01-15T08:00:00Z,alpha,Charge,CRITICAL,HARD,3/3,2027-01-15T07:59:50Z,"
                + "2027-01-15T05:13:20Z,CRITICAL - charge 9,load1=9;4;8,0.25,0,0", ligne);
    }

    @Test
    void unServiceJamaisControleEstEnAttente() throws IOException {
        export.ecrire();
        var ligne = lignes().stream().filter(x -> x.contains(",Charge,")).findFirst().orElseThrow();
        assertTrue(ligne.contains(",alpha,Charge,EN_ATTENTE,"), ligne);
    }

    @Test
    void lesChampsAvecVirguleGuillemetOuSautDeLigneSontProtegesCommeUnCsv() throws IOException {
        maj("Charge", Map.of("has_been_checked", 1, "plugin_output", "dit \"ok\", puis\nencore"));
        export.ecrire();
        String texte = Files.readString(sortie.resolve("services.csv"), StandardCharsets.UTF_8);
        assertTrue(texte.contains("\"dit \"\"ok\"\", puis\nencore\""), texte);
        assertTrue(texte.contains(",\"Disque, /\","), texte);
    }

    @Test
    void uneNouvelleEcritureRemplaceLaPrecedenteSansFichierTemporaire() throws IOException {
        export.ecrire();
        maj("Charge", Map.of("has_been_checked", 1, "plugin_output", "deuxième"));
        export.ecrire();
        assertTrue(Files.readString(sortie.resolve("services.csv")).contains("deuxième"));
        assertEquals(3, lignes().size());
        try (Stream<Path> fichiers = Files.list(sortie)) {
            assertEquals(List.of("services.csv"), fichiers.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void ledossierManquantEstCree() throws IOException {
        var autre = new ExportCsv(donnees, sortie.resolve("sous/dossier/services.csv"), () -> 0L);
        autre.ecrire();
        assertFalse(Files.readAllLines(sortie.resolve("sous/dossier/services.csv")).isEmpty());
    }

    @Test
    void lesAutresUtilisateursPeuventLireLeFichier() throws IOException {
        export.ecrire();
        var droits = Files.getPosixFilePermissions(sortie.resolve("services.csv"));
        assertTrue(droits.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ), droits.toString());
    }
}
