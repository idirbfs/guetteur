package com.homelab.app.scheduler.run.executors;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Application des sorties déclarées d'un job HTTP (chemin JSON) et SQL_SCRIPT (colonne de la première ligne). */
class SortiesDeclareesTest {

    @Test
    void httpExtraitLesChemins() {
        Map<String, String> s = new LinkedHashMap<>();
        assertThat(HttpExecutor.extraireSorties("ID=data.id\nNOM=data.items[1].nom", "{\"data\":{\"id\":9,\"items\":[{},{\"nom\":\"b\"}]}}", s)).isNull();
        assertThat(s).containsEntry("ID", "9").containsEntry("NOM", "b");
    }

    @Test
    void httpCheminAbsentOuCorpsNonJsonEchoue() {
        assertThat(HttpExecutor.extraireSorties("X=a.b", "{\"a\":{}}", new LinkedHashMap<>())).contains("introuvable");
        assertThat(HttpExecutor.extraireSorties("X=a", "texte brut", new LinkedHashMap<>())).contains("pas du JSON");
        assertThat(HttpExecutor.extraireSorties(null, "texte brut", new LinkedHashMap<>())).isNull();
    }

    @Test
    void sqlLitLaPremiereLigneParLibelleOuRang() {
        List<String[]> premiere = List.of(new String[]{"id", "Nom"}, new String[]{"5", "dupont"});
        Map<String, String> s = new LinkedHashMap<>();
        assertThat(SqlScriptExecutor.sortiesDeclarees("A=NOM\nB=1", premiere, s)).isNull();
        assertThat(s).containsEntry("A", "dupont").containsEntry("B", "5");
    }

    @Test
    void sqlColonneInconnueOuAucuneLigneEchoue() {
        List<String[]> premiere = List.of(new String[]{"id"}, new String[]{"5"});
        assertThat(SqlScriptExecutor.sortiesDeclarees("A=zz", premiere, new LinkedHashMap<>())).contains("introuvable");
        assertThat(SqlScriptExecutor.sortiesDeclarees("A=id", List.of(), new LinkedHashMap<>())).contains("aucune ligne");
        assertThat(SqlScriptExecutor.sortiesDeclarees("", List.of(), new LinkedHashMap<>())).isNull();
    }
}
