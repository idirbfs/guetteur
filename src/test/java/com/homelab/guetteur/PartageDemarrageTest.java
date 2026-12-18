package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.homelab.guetteur.config.ErreurConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class PartageDemarrageTest {

    @TempDir
    Path racine;

    private GuetteurProperties reglages(Map<String, String> valeurs) throws IOException {
        var texte = new StringBuilder("define command {\n command_name c\n command_line /p/c\n}\n");
        for (String h : new String[] {"alpha", "bravo", "charlie", "delta", "echo", "foxtrot"}) {
            texte.append("define host {\n host_name ").append(h).append("\n check_command c\n}\n");
        }
        Files.writeString(racine.resolve("a.cfg"), texte);
        var source = new java.util.HashMap<>(valeurs);
        source.put("guetteur.configuration", racine.toString());
        return new Binder(new MapConfigurationPropertySource(source)).bindOrCreate("guetteur", GuetteurProperties.class);
    }

    private Set<String> hotes(GuetteurProperties reglages) {
        var noms = new HashSet<String>();
        new ConfigurationGuetteur().donnees(reglages, null, null, null).surveilles()
                .forEach(s -> noms.add(s.definition().hote()));
        return noms;
    }

    @Test
    void sansPartageToutesLesHotesSontChargees() throws IOException {
        assertEquals(6, hotes(reglages(Map.of())).size());
    }

    @Test
    void deuxReplicasSePartagentLesHotesSansRecouvrement() throws IOException {
        var zero = hotes(reglages(Map.of("guetteur.partage.total", "2", "guetteur.partage.indice", "0")));
        var un = hotes(reglages(Map.of("guetteur.partage.total", "2", "guetteur.partage.indice", "1")));
        var union = new ArrayList<>(zero);
        union.addAll(un);
        assertEquals(6, union.size(), "aucun hôte en double ni perdu");
        assertEquals(6, new HashSet<>(union).size());
    }

    @Test
    void unIndiceHorsBornesArreteLeDemarrageAvecUnMessage() throws IOException {
        var reglages = reglages(Map.of("guetteur.partage.total", "2", "guetteur.partage.indice", "2"));
        var erreur = assertThrows(ErreurConfiguration.class, () -> new ConfigurationGuetteur().donnees(reglages, null, null, null));
        assertEquals(true, erreur.getMessage().contains("hors de 0 à 1"), erreur.getMessage());
    }
}
