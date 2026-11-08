package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.UnknownVariableException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Rendu {{NOM}} des payloads HTTP et K8S_JOB. */
class TemplateRendererTest {

    private final TemplateRenderer renderer = new TemplateRenderer();

    @Test
    void renduRemplaceEtRefuseLInconnue() {
        Map<String, String> vars = Map.of("URL_BASE", "http://h:8080", "RUN_ID", "42");
        assertThat(renderer.render("{{URL_BASE}}/ping?run={{ RUN_ID }}", vars))
                .isEqualTo("http://h:8080/ping?run=42");

        assertThatThrownBy(() -> renderer.render("{{URL_BASE}}/{{ABSENTE}}", vars))
                .isInstanceOf(UnknownVariableException.class)
                .hasMessage("Variable inconnue : ABSENTE");
    }

    @Test
    void texteSansAccoladesRenduTelQuel() {
        String texte = "echo ${HOME} $X { pas un modèle }";
        assertThat(renderer.render(texte, Map.of())).isSameAs(texte);
        assertThat(renderer.render(null, Map.of())).isNull();
        // {{ ... }} qui n'est pas un nom de variable (gabarit tiers) : laissé intact
        assertThat(renderer.render("{{.Values.x}} {{}}", Map.of())).isEqualTo("{{.Values.x}} {{}}");
    }

    @Test
    void valeurNonReinterpretee() {
        // une valeur contenant {{...}} n'est pas re-rendue (pas d'injection récursive)
        assertThat(renderer.render("a={{A}}", Map.of("A", "{{B}}", "B", "secret")))
                .isEqualTo("a={{B}}");
    }

    @Test
    void jsonResteValideAvecGuillemetsDansLaValeur() throws Exception {
        String valeur = "il a dit \"bonjour\" \\ puis\nau revoir";
        String payload = "{\"url\":\"{{URL_BASE}}/x\",\"body\":{\"message\":\"{{MESSAGE}}\"},\"n\":{{N}}}";
        String rendu = renderer.render(payload,
                Map.of("URL_BASE", "http://h", "MESSAGE", valeur, "N", "3"));

        JsonNode json = new ObjectMapper().readTree(rendu);
        assertThat(json.get("url").asText()).isEqualTo("http://h/x");
        assertThat(json.get("body").get("message").asText()).isEqualTo(valeur);
        // hors d'une chaîne JSON : substitution brute (nombre, booléen… à la charge de l'auteur)
        assertThat(json.get("n").asInt()).isEqualTo(3);
    }

    @Test
    void urlSimpleSubstitueeBrute() {
        // payload non JSON : aucune transformation de la valeur (encodage URL à la charge de l'auteur)
        assertThat(renderer.render("http://h/q?x=\"{{V}}\"", Map.of("V", "a\"b")))
                .isEqualTo("http://h/q?x=\"a\"b\"");
        // un payload commençant par {{ n'est pas du JSON
        assertThat(renderer.render("{{URL_BASE}}/p", Map.of("URL_BASE", "http://h")))
                .isEqualTo("http://h/p");
    }

    @Test
    void redactMasqueLesPlusLongsDAbord() {
        // "abc" est contenu dans "abcdef" : traité après, il ne laisse pas "***def" visible
        assertThat(ExecutorSupport.redact("x=abcdef y=abc", Set.of("abc", "abcdef")))
                .isEqualTo("x=*** y=***");
        Set<String> avecVides = new HashSet<>();
        avecVides.add(null);
        avecVides.add("");
        assertThat(ExecutorSupport.redact("texte", avecVides)).isEqualTo("texte");
        assertThat(ExecutorSupport.redact(null, Set.of("a"))).isNull();
        assertThat(ExecutorSupport.redact("texte", null)).isEqualTo("texte");
    }
}
