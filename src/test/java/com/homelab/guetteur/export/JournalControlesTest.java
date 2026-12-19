package com.homelab.guetteur.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Traitement.Transition;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalControlesTest {

    private static final String ENTETE = "horodatage,hote,service,etat,type_etat,tentative,evenement,sortie,mesures,"
            + "duree_controle_s";
    private static final long JOUR_1 = 1_800_000_000L; // 2027-01-15T08:00:00Z

    @TempDir
    Path configuration;

    @TempDir
    Path sortie;

    private Donnees donnees;
    private final AtomicLong horloge = new AtomicLong(JOUR_1);
    private JournalControles journal;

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
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(configuration));
        journal = new JournalControles(sortie, "controles", horloge::get);
    }

    private Donnees.Surveille charge() {
        return donnees.trouver("alpha", "Charge").orElseThrow();
    }

    /** Ce que Traitement fait : la ligne est déjà à jour quand l'observateur est appelé. */
    private void resultat(Donnees.Surveille cible, boolean connuAvant, int etatAvant, int dernierHard, int etat, int type,
            int essai, String texte) {
        cible.ligne().maj(Map.of("plugin_output", texte, "perf_data", "load1=1", "execution_time", 0.5,
                "max_check_attempts", 3));
        journal.apres(cible, new Transition(connuAvant, etatAvant, 1, etat, type, essai, dernierHard, texte));
    }

    private List<String> lignes() throws IOException {
        return Files.readAllLines(sortie.resolve("controles-2027-01-15.csv"), StandardCharsets.UTF_8);
    }

    private String derniere() throws IOException {
        var l = lignes();
        return l.get(l.size() - 1);
    }

    @Test
    void avecUneFileLesLignesSontEcritesEnLotParUnFilDedieSansBloquerLAppelant() throws Exception {
        journal = new JournalControles(sortie, "controles", horloge::get).avecFile(100);
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - un");
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - deux");
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - trois");
        journal.close();
        var l = lignes();
        assertEquals(4, l.size(), l.toString());
        assertEquals(ENTETE, l.get(0));
        assertTrue(l.get(1).contains("OK - un") && l.get(2).contains("OK - deux") && l.get(3).contains("OK - trois"), l.toString());
        assertEquals(0, journal.perdues());
    }

    @Test
    void avecUneFileUneEcritureImpossibleCompteLesLignesPerduesSansLever() throws Exception {
        Files.writeString(sortie.resolve("fichier"), "x");
        journal = new JournalControles(sortie.resolve("fichier"), "controles", horloge::get).avecFile(100);
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - un");
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - deux");
        journal.close();
        assertEquals(2, journal.perdues());
    }

    @Test
    void unSuccesEstJournaliseAvecSesMesuresEtSaDuree() throws IOException {
        resultat(charge(), true, 0, 0, 0, 1, 1, "OK - charge 1");
        assertEquals(ENTETE, lignes().get(0));
        assertEquals("2027-01-15T08:00:00Z,alpha,Charge,OK,HARD,1/3,CONTROLE,OK - charge 1,load1=1,0.5", derniere());
    }

    @Test
    void unEchecSoftEstUnControleSansAlarme() throws IOException {
        resultat(charge(), true, 0, 0, 2, 0, 1, "CRITICAL - 1");
        assertTrue(derniere().contains(",CRITICAL,SOFT,1/3,CONTROLE,"), derniere());
    }

    @Test
    void lePassageEnHardDUnEtatEnEchecEstUneAlarme() throws IOException {
        resultat(charge(), true, 2, 0, 2, 1, 3, "CRITICAL - 3");
        assertTrue(derniere().contains(",CRITICAL,HARD,3/3,ALARME,"), derniere());
    }

    @Test
    void unEchecHardQuiSeRepeteEstUnControle() throws IOException {
        resultat(charge(), true, 2, 2, 2, 1, 3, "CRITICAL - encore");
        assertTrue(derniere().contains(",CRITICAL,HARD,3/3,CONTROLE,"), derniere());
    }

    @Test
    void unAutreEtatHardEnEchecEstUneNouvelleAlarme() throws IOException {
        resultat(charge(), true, 2, 2, 1, 1, 3, "WARNING - moins grave");
        assertTrue(derniere().contains(",WARNING,HARD,3/3,ALARME,"), derniere());
    }

    @Test
    void leRetourAOkApresUneAlarmeHardEstUneContreAlarme() throws IOException {
        resultat(charge(), true, 2, 2, 0, 1, 1, "OK - revenu");
        assertTrue(derniere().contains(",OK,HARD,1/3,CONTRE_ALARME,"), derniere());
    }

    @Test
    void leRetourAOkApresUnSeulEchecSoftNEstPasUneContreAlarme() throws IOException {
        resultat(charge(), true, 2, 0, 0, 1, 1, "OK - revenu");
        assertTrue(derniere().contains(",OK,HARD,1/3,CONTROLE,"), derniere());
    }

    @Test
    void lePremierResultatOkEstUnControleEtLePremierEchecHardUneAlarme() throws IOException {
        resultat(charge(), false, 0, 0, 0, 1, 1, "OK - premier");
        assertTrue(derniere().contains(",CONTROLE,"), derniere());
        resultat(charge(), false, 0, 0, 2, 1, 3, "CRITICAL - premier");
        assertTrue(derniere().contains(",ALARME,"), derniere());
    }

    @Test
    void unHoteSeJournaliseSansServiceAvecSesEtatsDHote() throws IOException {
        var hote = donnees.trouver("alpha", null).orElseThrow();
        hote.ligne().maj(Map.of("max_check_attempts", 3));
        journal.apres(hote, new Transition(true, 0, 1, 1, 1, 3, 0, "DOWN - muet"));
        assertTrue(derniere().contains(",alpha,,DOWN,HARD,3/3,ALARME,DOWN - muet,"), derniere());
    }

    @Test
    void lesChampsAvecVirguleOuGuillemetSontProtegesCommeUnCsv() throws IOException {
        resultat(charge(), true, 0, 0, 0, 1, 1, "dit \"ok\", puis voilà");
        assertTrue(derniere().contains(",CONTROLE,\"dit \"\"ok\"\", puis voilà\","), derniere());
    }

    @Test
    void lesLignesSAjoutentEtLEnteteNEstEcritQuUneFoisMemeApresUnRedemarrage() throws IOException {
        resultat(charge(), true, 0, 0, 0, 1, 1, "un");
        journal = new JournalControles(sortie, "controles", horloge::get);
        resultat(charge(), true, 0, 0, 0, 1, 1, "deux");
        var l = lignes();
        assertEquals(3, l.size(), l.toString());
        assertEquals(1, l.stream().filter(ENTETE::equals).count());
        assertTrue(l.get(1).contains(",un,") && l.get(2).contains(",deux,"), l.toString());
    }

    @Test
    void unNouveauJourOuvreUnNouveauFichierAvecSonEntete() throws IOException {
        resultat(charge(), true, 0, 0, 0, 1, 1, "veille");
        horloge.set(JOUR_1 + 86_400);
        resultat(charge(), true, 0, 0, 0, 1, 1, "lendemain");
        var suivant = Files.readAllLines(sortie.resolve("controles-2027-01-16.csv"));
        assertEquals(List.of(ENTETE, "2027-01-16T08:00:00Z,alpha,Charge,OK,HARD,1/3,CONTROLE,lendemain,load1=1,0.5"),
                suivant);
        assertEquals(2, lignes().size(), "le fichier de la veille ne bouge plus");
    }

    @Test
    void lePrefixeDistingueLesReplicas() throws IOException {
        journal = new JournalControles(sortie, "controles-1", horloge::get);
        resultat(charge(), true, 0, 0, 0, 1, 1, "x");
        try (Stream<Path> fichiers = Files.list(sortie)) {
            assertEquals(List.of("controles-1-2027-01-15.csv"), fichiers.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void lesAutresUtilisateursPeuventLireLeFichier() throws IOException {
        resultat(charge(), true, 0, 0, 0, 1, 1, "x");
        var droits = Files.getPosixFilePermissions(sortie.resolve("controles-2027-01-15.csv"));
        assertTrue(droits.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ), droits.toString());
    }
}
