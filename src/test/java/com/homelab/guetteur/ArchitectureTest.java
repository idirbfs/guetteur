package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Garde l'architecture par fonctionnalité : aucun cycle entre paquets, le modèle reste neutre, aucun paquet n'importe la racine
 * (le câblage). Lit les imports du code source, sans bibliothèque d'analyse.
 */
class ArchitectureTest {

    private static final Path RACINE = Path.of("src/main/java/com/homelab/guetteur");
    private static final Pattern IMPORT_PAQUET = Pattern.compile("^import (?:static )?com\\.homelab\\.guetteur\\.([a-z]+)\\.", Pattern.MULTILINE);
    private static final Pattern IMPORT_RACINE = Pattern.compile("^import (?:static )?com\\.homelab\\.guetteur\\.[A-Z]", Pattern.MULTILINE);

    private static final Map<String, Set<String>> DEPENDANCES = new TreeMap<>();
    private static final List<String> IMPORTS_DE_LA_RACINE = new ArrayList<>();

    @BeforeAll
    static void lire() throws IOException {
        try (Stream<Path> fichiers = Files.walk(RACINE)) {
            for (Path f : fichiers.filter(p -> p.toString().endsWith(".java")).toList()) {
                Path relatif = RACINE.relativize(f);
                String paquet = relatif.getNameCount() > 1 ? relatif.getName(0).toString() : "";
                if (paquet.isEmpty()) {
                    continue;
                }
                String source = Files.readString(f);
                var m = IMPORT_PAQUET.matcher(source);
                while (m.find()) {
                    if (!m.group(1).equals(paquet)) {
                        DEPENDANCES.computeIfAbsent(paquet, k -> new TreeSet<>()).add(m.group(1));
                    }
                }
                if (IMPORT_RACINE.matcher(source).find()) {
                    IMPORTS_DE_LA_RACINE.add(relatif.toString());
                }
            }
        }
    }

    @Test
    void ilExisteDesPaquetsParFonctionnalite() {
        assertTrue(DEPENDANCES.size() >= 8, "paquets lus : " + DEPENDANCES.keySet());
    }

    @Test
    void aucunCycleEntreLesPaquets() {
        var cycles = new TreeSet<String>();
        for (String depart : DEPENDANCES.keySet()) {
            chercher(depart, depart, List.of(depart), cycles);
        }
        assertEquals(Set.of(), cycles, "cycles entre paquets : " + cycles);
    }

    private static void chercher(String depart, String courant, List<String> chemin, Set<String> cycles) {
        for (String suivant : DEPENDANCES.getOrDefault(courant, Set.of())) {
            if (suivant.equals(depart)) {
                cycles.add(String.join(" -> ", chemin) + " -> " + depart);
            } else if (!chemin.contains(suivant) && suivant.compareTo(depart) > 0) {
                var plus = new ArrayList<>(chemin);
                plus.add(suivant);
                chercher(depart, suivant, plus, cycles);
            }
        }
    }

    @Test
    void leModeleNeDependQueDeLaConfiguration() {
        assertEquals(Set.of("config"), DEPENDANCES.getOrDefault("modele", Set.of()));
    }

    @Test
    void laConfigurationNeDependDeRien() {
        assertEquals(Set.of(), DEPENDANCES.getOrDefault("config", Set.of()));
    }

    @Test
    void aucunPaquetNImporteLaRacine() {
        assertEquals(List.of(), IMPORTS_DE_LA_RACINE, "ces fichiers importent une classe de la racine (le câblage)");
    }
}
