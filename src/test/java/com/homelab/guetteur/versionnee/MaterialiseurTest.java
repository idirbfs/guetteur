package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.homelab.guetteur.suivi.Base;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MaterialiseurTest {

    @TempDir
    Path destination;

    private Base base;
    private DepotVersions depot;

    @BeforeEach
    void ouvrir() {
        base = Base.memoire();
        depot = new DepotVersions(base);
    }

    @AfterEach
    void fermer() {
        base.close();
    }

    private FichierDecoupe fichier(String nom) {
        return FichierDecoupe.decouper("define host {\n    host_name " + nom + "\n}\n");
    }

    private Lot lot(String application, Map<String, FichierDecoupe> fichiers) {
        var versions = new LinkedHashMap<String, Long>();
        fichiers.forEach((chemin, contenu) -> versions.put(chemin,
                depot.version(application, chemin, Texte.empreinte(contenu.regenerer()), contenu, 1)));
        long id = depot.creerLot(application, Origine.SCRUTATION, 1, Statut.ACTIF, versions, "", 1);
        return depot.lot(id).orElseThrow();
    }

    @Test
    void l_arborescenceEcriteContientExactementLesFichiersDuLot() throws IOException {
        var web = lot("web", Map.of("h.cfg", fichier("a"), "sous/dossier/s.cfg", fichier("b")));
        var bdd = lot("bdd", Map.of("x.cfg", fichier("c")));
        new Materialiseur(depot).ecrire(Map.of("web", web, "bdd", bdd), destination);
        try (Stream<Path> fichiers = Files.walk(destination)) {
            var relatifs = fichiers.filter(Files::isRegularFile).map(f -> destination.relativize(f).toString())
                    .sorted().toList();
            assertEquals(List.of("bdd/x.cfg", "web/h.cfg", "web/sous/dossier/s.cfg"), relatifs);
        }
        assertEquals(fichier("a").regenerer(), Files.readString(destination.resolve("web/h.cfg")));
    }

    @Test
    void unFichierAbsentDuLotNEstPasEcrit() throws IOException {
        var v1 = lot("web", Map.of("h.cfg", fichier("a"), "s.cfg", fichier("b")));
        var v2 = lot("web", Map.of("h.cfg", fichier("a")));
        new Materialiseur(depot).ecrire(Map.of("web", v2), destination);
        assertFalse(Files.exists(destination.resolve("web/s.cfg")));
        assertEquals(2, v1.fichiers().size());
    }

    @Test
    void unCheminQuiSortDuDossierEstRefuse() {
        var mauvais = lot("web", Map.of("../../evasion.cfg", fichier("a")));
        assertThrows(IllegalArgumentException.class,
                () -> new Materialiseur(depot).ecrire(Map.of("web", mauvais), destination));
    }
}
