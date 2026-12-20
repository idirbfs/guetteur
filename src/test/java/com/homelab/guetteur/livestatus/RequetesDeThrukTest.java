package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Rejoue les requêtes réellement envoyées par Thruk 3.34, relevées dans le journal de Guetteur. */
class RequetesDeThrukTest {

    private final Donnees donnees = new Donnees();

    static Stream<Path> requetes() throws IOException, URISyntaxException {
        return Files.list(Path.of(RequetesDeThrukTest.class.getResource("/lql/requetes").toURI())).sorted();
    }

    @ParameterizedTest
    @MethodSource("requetes")
    void requeteDeThrukAcceptee(Path fichier) throws IOException {
        var lignes = Files.readAllLines(fichier).stream().filter(l -> !l.isEmpty()).toList();
        assertDoesNotThrow(() -> {
            var requete = (Requete) Analyseur.analyser(lignes);
            var table = donnees.table(requete.table()).orElseThrow();
            Format.corps(Executeur.executer(requete, table),
                    requete.entetes().getOrDefault("OutputFormat", "csv"), false);
        });
    }
}
