package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Compare à ce que répond Naemon 1.6.0 (réponse de « GET columns » sur sa configuration de démonstration). */
class ReferenceNaemonTest {

    private final Donnees donnees = new Donnees();

    @Test
    void memesColonnesEtMemesTypesQueNaemon() throws IOException {
        List<List<String>> reference;
        try (var flux = getClass().getResourceAsStream("/lql/naemon/colonnes.json")) {
            reference = JsonMapper.shared().readValue(flux, new TypeReference<>() { });
        }
        var guetteur = donnees.table("columns").orElseThrow().lignes();
        var ecarts = new ArrayList<String>();
        for (var colonne : reference) {
            if (donnees.table(colonne.get(0)).isEmpty()) {
                continue; // table que Guetteur ne sert pas encore : refusée par un 404
            }
            var trouvee = guetteur.stream()
                    .filter(l -> l.get("table").equals(colonne.get(0)) && l.get("name").equals(colonne.get(1)))
                    .map(l -> String.valueOf(l.get("type")))
                    .findFirst().orElse("absente");
            if (!trouvee.equals(colonne.get(2))) {
                ecarts.add(colonne.get(0) + "." + colonne.get(1) + " : " + trouvee + " au lieu de " + colonne.get(2));
            }
        }
        assertEquals(List.of(), ecarts);
    }

    @Test
    void enTetesDesStatistiquesCommeNaemon() {
        var requete = (Requete) Analyseur.analyser(
                List.of("GET services", "Columns: host_name", "Stats: state = 0", "Stats: avg latency"));
        var resultat = Executeur.executer(requete, donnees.table("services").orElseThrow());
        assertEquals(List.of("host_name", "stats_1", "stats_2"), resultat.colonnes());
    }
}
