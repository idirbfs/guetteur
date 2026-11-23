package com.homelab.app.execution.lecture;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode postgres (défaut) : la façade n'ajoute rien, les écrans gardent leurs requêtes. */
@SpringBootTest
class LecteurPostgresTest {

    @Autowired LecteurExecutions lecteur;

    @Test
    void aucunApportEnModePostgres() {
        assertThat(lecteur).isInstanceOf(LecteurPostgres.class);
        assertThat(lecteur.actif()).isFalse();
        assertThat(lecteur.productions(Set.of())).isEmpty();
        assertThat(lecteur.production(1)).isEmpty();
    }
}
