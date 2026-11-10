package com.homelab.app.scheduler.run.fichiers;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Confinement des chemins locaux : tout ce qui sort de la racine est refusé avant le moindre accès. */
class CheminsLocauxTest {

    @TempDir Path temp;

    private Path racine;
    private Path dehors;
    private CheminsLocaux chemins;

    @BeforeEach
    void preparer() throws Exception {
        racine = Files.createDirectory(temp.resolve("racine"));
        dehors = Files.createDirectory(temp.resolve("dehors"));
        Files.writeString(dehors.resolve("secret.txt"), "interdit");
        chemins = CheminsLocaux.ouvrir(racine.toString());
    }

    @Test
    void cheminRelatifResoluSousLaRacine() throws Exception {
        Files.createDirectories(racine.resolve("in"));
        Path p = chemins.resoudre("in/fichier.csv");
        assertThat(p).isEqualTo(racine.toRealPath().resolve("in/fichier.csv"));
    }

    @Test
    void cheminAbsoluSousLaRacineAccepte() throws Exception {
        Path p = chemins.resoudre(racine.resolve("in/x.csv").toString());
        assertThat(p).isEqualTo(racine.toRealPath().resolve("in/x.csv"));
    }

    @Test
    void racineConfigureeViaUnLienSymboliqueAccepteLesDeuxFormes() throws Exception {
        Path lien = Files.createSymbolicLink(temp.resolve("lien-racine"), racine);
        CheminsLocaux viaLien = CheminsLocaux.ouvrir(lien.toString());
        assertThat(viaLien.resoudre(lien.resolve("a.txt").toString())).isEqualTo(racine.toRealPath().resolve("a.txt"));
        assertThat(viaLien.resoudre(racine.resolve("a.txt").toString())).isEqualTo(racine.toRealPath().resolve("a.txt"));
    }

    @Test
    void pointPointRefuse() {
        assertThatThrownBy(() -> chemins.resoudre("../dehors/secret.txt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("..");
        assertThatThrownBy(() -> chemins.resoudre("in/../../dehors/secret.txt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("..");
        assertThatThrownBy(() -> chemins.resoudre("in\\..\\x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("..");
    }

    @Test
    void pointPointMemeQuiResteDansLaRacineRefuse() {
        assertThatThrownBy(() -> chemins.resoudre("in/../out/x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("..");
    }

    @Test
    void absoluHorsRacineRefuse() {
        assertThatThrownBy(() -> chemins.resoudre(dehors.resolve("secret.txt").toString()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("hors de la racine");
        assertThatThrownBy(() -> chemins.resoudre("/etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("hors de la racine");
    }

    @Test
    void prefixeDeNomSansEtreSousLaRacineRefuse() throws Exception {
        Path voisin = Files.createDirectory(temp.resolve("racine-voisine"));
        assertThatThrownBy(() -> chemins.resoudre(voisin.resolve("x").toString()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("hors de la racine");
    }

    @Test
    void lienSymboliqueDeFichierSortantRefuse() throws Exception {
        Files.createSymbolicLink(racine.resolve("sortie.txt"), dehors.resolve("secret.txt"));
        assertThatThrownBy(() -> chemins.resoudre("sortie.txt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lien symbolique");
    }

    @Test
    void lienSymboliqueDeRepertoireSortantRefuseMemePourUnFichierAInventer() throws Exception {
        Files.createSymbolicLink(racine.resolve("passerelle"), dehors);
        assertThatThrownBy(() -> chemins.resoudre("passerelle/secret.txt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lien symbolique");
        assertThatThrownBy(() -> chemins.resoudre("passerelle/nouveau/fichier.txt"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lien symbolique");
    }

    @Test
    void lienSymboliqueNonResoluRefuse() throws Exception {
        Files.createSymbolicLink(racine.resolve("pendant"), dehors.resolve("n-existe-pas"));
        assertThatThrownBy(() -> chemins.resoudre("pendant"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lien symbolique");
    }

    @Test
    void lienSymboliqueQuiResteDansLaRacineAccepte() throws Exception {
        Files.createDirectories(racine.resolve("reel"));
        Files.writeString(racine.resolve("reel/a.txt"), "ok");
        Files.createSymbolicLink(racine.resolve("alias"), racine.resolve("reel"));
        assertThat(chemins.resoudre("alias/a.txt")).isNotNull();
    }

    @Test
    void videNulOuCaractereNulRefuses() {
        assertThatThrownBy(() -> chemins.resoudre("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> chemins.resoudre("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> chemins.resoudre(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> chemins.resoudre("a\0b")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void racineVideOuInexistanteRefusee() {
        assertThatThrownBy(() -> CheminsLocaux.ouvrir("")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("local-root");
        assertThatThrownBy(() -> CheminsLocaux.ouvrir(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CheminsLocaux.ouvrir(temp.resolve("absente").toString()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("local-root");
    }

    @Test
    void racineAssezCommuneRefusee() {
        assertThatThrownBy(() -> CheminsLocaux.ouvrir("/")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("local-root");
    }
}
