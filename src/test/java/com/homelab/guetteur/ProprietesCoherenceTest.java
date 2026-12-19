package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.livestatus.LivestatusProperties;
import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Tout réglage a sa ligne, commentée, dans application.properties, et la valeur écrite est la valeur par défaut. */
class ProprietesCoherenceTest {

    private static Properties fichier() throws IOException {
        var p = new Properties();
        // le fichier de src/main : celui de src/test le remplace sur le chemin de classe des tests
        try (var entree = java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/resources/application.properties"))) {
            p.load(entree);
        }
        return p;
    }

    private static String kebab(String nom) {
        return nom.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase();
    }

    /** Les réglages d'un record, récursivement : {@code guetteur.partage.total}, etc. */
    private static void reglages(Class<?> type, String prefixe, List<String> sortie) {
        for (RecordComponent c : type.getRecordComponents()) {
            String nom = prefixe + "." + kebab(c.getName());
            if (c.getType().isRecord()) {
                reglages(c.getType(), nom, sortie);
            } else {
                sortie.add(nom);
            }
        }
    }

    @Test
    void chaqueReglageDeGuetteurEstDansApplicationProperties() throws IOException {
        var attendus = new ArrayList<String>();
        reglages(GuetteurProperties.class, "guetteur", attendus);
        reglages(LivestatusProperties.class, "guetteur.livestatus", attendus);
        var presents = fichier().stringPropertyNames();
        var manquants = new TreeSet<>(attendus);
        manquants.removeAll(presents);
        assertTrue(manquants.isEmpty(), "réglages absents de application.properties : " + manquants);
    }

    @Test
    void lesValeursEcritesSontLesValeursParDefaut() throws IOException {
        var ecrites = new Binder(new MapConfigurationPropertySource(fichier()));
        var vides = new Binder(new MapConfigurationPropertySource(Map.of()));
        assertEquals(vides.bindOrCreate("guetteur", GuetteurProperties.class),
                ecrites.bindOrCreate("guetteur", GuetteurProperties.class));
        assertEquals(vides.bindOrCreate("guetteur.livestatus", LivestatusProperties.class),
                ecrites.bindOrCreate("guetteur.livestatus", LivestatusProperties.class));
    }
}
