package com.homelab.app.scheduler.run.email;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Adresses et en-têtes de courrier : forme stricte, jamais de caractère de contrôle. */
class ValidateurDeCourrielTest {

    @Test
    void adressesNuesValides() {
        assertThat(ValidateurDeCourriel.problemeDAdresse("a@x.fr")).isNull();
        assertThat(ValidateurDeCourriel.problemeDAdresse("prenom.nom+rapport@sous.domaine.example")).isNull();
        assertThat(ValidateurDeCourriel.problemeDAdresse("root@localhost")).isNull();
        assertThat(ValidateurDeCourriel.problemeDAdresse("o'brien@x.fr")).isNull();
    }

    @Test
    void adressesInvalides() {
        for (String adresse : new String[]{null, "", "   ", "a", "a@", "@x.fr", "a@@x.fr", "a b@x.fr", "a@x .fr",
                "a@x.fr,b@x.fr", "a@x.fr;b@x.fr", "<a@x.fr>", "Nom <a@x.fr>", "\"a\"@x.fr", "a@x_y.fr", ".a@x.fr",
                "a..b@x.fr", "a@-x.fr", "a@x.fr-", "a@x..fr"}) {
            assertThat(ValidateurDeCourriel.problemeDAdresse(adresse)).as("adresse « %s »", adresse).isNotNull();
        }
    }

    @Test
    void adresseTropLongue() {
        String local = "a".repeat(64);
        String domaine = ("b".repeat(60) + ".").repeat(4) + "fr";
        assertThat(ValidateurDeCourriel.problemeDAdresse(local + "@" + domaine)).contains("254");
        assertThat(ValidateurDeCourriel.problemeDAdresse("a".repeat(65) + "@x.fr")).isNotNull();
    }

    @Test
    void adresseAvecSautDeLigneRefusee() {
        assertThat(ValidateurDeCourriel.problemeDAdresse("a@x.fr\r\nBcc: v@y.fr")).isNotNull();
        assertThat(ValidateurDeCourriel.problemeDAdresse("a@x.fr\n")).isNotNull();
    }

    @Test
    void enTeteAvecCaractereDeControleRefuse() {
        for (String valeur : new String[]{"a\rb", "a\nb", "a\r\nBcc: v@y.fr", "a\u0000b", "a\u0085b", "a b",
                "a b", "a\u007fb"}) {
            assertThat(ValidateurDeCourriel.problemeDEnTete("sujet", valeur)).as("valeur %s", valeur.length())
                    .contains("sujet");
        }
    }

    @Test
    void enTeteOrdinaireAccepte() {
        assertThat(ValidateurDeCourriel.problemeDEnTete("sujet", "Rapport du 2026-11-09 — éàü 日本")).isNull();
        assertThat(ValidateurDeCourriel.problemeDEnTete("sujet", "avec\ttabulation")).isNull();
    }

    @Test
    void messageNeReprendPasLesCaracteresDeControle() {
        String probleme = ValidateurDeCourriel.problemeDAdresse("a@x.fr\r\nBcc: v@y.fr");
        assertThat(probleme).doesNotContain("\r").doesNotContain("\n");
    }
}
