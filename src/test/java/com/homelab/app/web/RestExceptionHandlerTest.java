package com.homelab.app.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Correspondance exception -> statut HTTP du gestionnaire central (sans contexte Spring complet). */
class RestExceptionHandlerTest {

    @RestController
    static class Lanceur {
        @GetMapping("/requete-invalide")
        String requeteInvalide() {
            throw new RequeteInvalide("le nom est obligatoire");
        }

        @GetMapping("/argument-interne")
        String argumentInterne() {
            throw new IllegalArgumentException("détail interne à ne pas exposer");
        }

        @GetMapping("/etat-interne")
        String etatInterne() {
            throw new IllegalStateException("invariant violé");
        }

        @GetMapping("/nombre")
        String nombre(@RequestParam String valeur) {
            return String.valueOf(Long.parseLong(valeur));
        }

        @GetMapping("/date")
        String date(@RequestParam String valeur) {
            return Instant.parse(valeur).toString();
        }

        @GetMapping("/statut")
        String statut() {
            throw new ResponseStatusException(HttpStatus.I_AM_A_TEAPOT, "théière");
        }

        enum Couleur { ROUGE, VERT }

        record Corps(Couleur couleur) {
        }

        @org.springframework.web.bind.annotation.PostMapping("/corps")
        String corps(@org.springframework.web.bind.annotation.RequestBody Corps corps) {
            return String.valueOf(corps.couleur());
        }

        @GetMapping("/introuvable")
        String introuvable() {
            throw new ResourceNotFoundException("Job 12 introuvable");
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void preparer() {
        mvc = MockMvcBuilders.standaloneSetup(new Lanceur()).setControllerAdvice(new RestExceptionHandler()).build();
    }

    @Test
    void uneRequeteInvalideDonne400AvecLeMessage() throws Exception {
        mvc.perform(get("/requete-invalide"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("le nom est obligatoire"));
    }

    @Test
    void uneIllegalArgumentExceptionNonPrevueDonne500SansDetailInterne() throws Exception {
        mvc.perform(get("/argument-interne"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.reference").value(matchesPattern("[0-9a-f]{8}")))
                .andExpect(jsonPath("$.error").value(containsString("Erreur interne")))
                .andExpect(content().string(not(containsString("détail interne"))));
    }

    @Test
    void uneAutreExceptionDonne500() throws Exception {
        mvc.perform(get("/etat-interne"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(not(containsString("invariant"))));
    }

    @Test
    void unNombreOuUneDateMalFormesDonnent400() throws Exception {
        mvc.perform(get("/nombre").param("valeur", "abc")).andExpect(status().isBadRequest());
        mvc.perform(get("/date").param("valeur", "hier")).andExpect(status().isBadRequest());
    }

    @Test
    void lesExceptionsStandardDeSpringGardentLeurStatut() throws Exception {
        mvc.perform(get("/statut")).andExpect(status().isIAmATeapot());
        mvc.perform(get("/nombre")).andExpect(status().isBadRequest()); // paramètre manquant
        // corps JSON illisible (valeur d'énumération inconnue) : 400 de Spring, pas une erreur interne
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/corps")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content("{\"couleur\":\"BLEU\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void lesExceptionsDejaGereesSontInchangees() throws Exception {
        mvc.perform(get("/introuvable"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Job 12 introuvable"));
    }
}
