package com.homelab.app;

import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.UnknownVariableException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Rendu d'un texte brut (sujet, corps de courrier) : substitution littérale, jamais d'échappement JSON. */
class TemplateRendererTexteTest {

    private final TemplateRenderer renderer = new TemplateRenderer();

    @Test
    void substitutionBruteSansEchappementJson() {
        String valeur = "a\"b\\c\nd";
        assertThat(renderer.renderTexte("Bonjour {{ NOM }}, {{NOM}}", Map.of("NOM", valeur)))
                .isEqualTo("Bonjour " + valeur + ", " + valeur);
    }

    @Test
    void texteQuiRessembleAJsonResteUnTexte() {
        // le rendu « payload » prendrait ces textes pour du JSON et échapperait les guillemets de la valeur
        assertThat(renderer.renderTexte("[ALERTE] \"{{X}}\"", Map.of("X", "a\"b"))).isEqualTo("[ALERTE] \"a\"b\"");
        assertThat(renderer.renderTexte("{\"k\":\"{{X}}\"}", Map.of("X", "a\"b"))).isEqualTo("{\"k\":\"a\"b\"}");
    }

    @Test
    void variableInconnue() {
        assertThatThrownBy(() -> renderer.renderTexte("x {{ABSENTE}}", Map.of()))
                .isInstanceOf(UnknownVariableException.class).hasMessageContaining("ABSENTE");
    }

    @Test
    void uneSeulePasseEtMarqueursEtrangersIntacts() {
        assertThat(renderer.renderTexte("{{A}} {{}} {{1x}} {{ a b }}", Map.of("A", "{{B}}", "B", "non")))
                .isEqualTo("{{B}} {{}} {{1x}} {{ a b }}");
    }

    @Test
    void sansMarqueurOuNul() {
        assertThat(renderer.renderTexte("rien", Map.of())).isEqualTo("rien");
        assertThat(renderer.renderTexte(null, Map.of())).isNull();
    }

    @Test
    void transformationAppliqueeACHaqueValeurSubstituee() {
        List<String> vues = new ArrayList<>();
        String rendu = renderer.renderTexte("<b>{{X}}</b> {{Y}}", Map.of("X", "<i>", "Y", "a&b"), valeur -> {
            vues.add(valeur);
            return valeur.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        });
        assertThat(rendu).isEqualTo("<b>&lt;i&gt;</b> a&amp;b");
        assertThat(vues).containsExactly("<i>", "a&b");
    }
}
