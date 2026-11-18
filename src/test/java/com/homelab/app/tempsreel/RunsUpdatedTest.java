package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code RUNS_UPDATED} : trame sans donnée, livrée à toute session, diffusion locale au seul changement. */
@SpringBootTest
class RunsUpdatedTest {

    private final ConcentrateurSessions concentrateur = new ConcentrateurSessions(new TempsReelMetrics(new SimpleMeterRegistry()));

    @Autowired JdbcTemplate jdbc;
    @Autowired ClockService horloge;
    @Autowired ResolveurContexte resolveur;

    @AfterEach
    void arreter() {
        concentrateur.arreter();
    }

    @Test
    void laTrameNePorteQueLeTypeEtLInstant() {
        assertThat(EvenementTempsReel.runs().avecTs(Instant.parse("2026-11-18T12:00:00Z")).versJson())
                .isEqualTo("{\"type\":\"RUNS_UPDATED\",\"ts\":\"2026-11-18T12:00:00Z\"}");
    }

    @Test
    void toutesLesSessionsLeRecoivent() {
        EvenementTempsReel e = EvenementTempsReel.runs();
        assertThat(new SessionTempsReel("s", null, Set.of("*"), null, 10, Runnable::run, (s, r) -> { }).accepte(e)).isTrue();
        assertThat(new SessionTempsReel("s", null, Set.of("APP"), null, 10, Runnable::run, (s, r) -> { }).accepte(e)).isTrue();
        assertThat(new SessionTempsReel("s", null, Set.of(), null, 10, Runnable::run, (s, r) -> { }).accepte(e)).isTrue();
    }

    @Test
    void leResolveurLaisseL_evenementTelQuel() {
        EvenementTempsReel e = EvenementTempsReel.runs();
        assertThat(resolveur.completer(e)).isSameAs(e);
    }

    @Test
    void diffuseSeulementQuandLeFiligraneOuLeNombreEnCoursChange() throws Exception {
        CanalCapture canal = new CanalCapture();
        concentrateur.enregistrer(new SessionTempsReel("s", canal, Set.of("*"), null, 10, concentrateur.executeurEnvoi(),
                concentrateur::echecSession));
        AnnonceRuns annonce = new AnnonceRuns(jdbc, concentrateur, horloge, 0);

        annonce.observer(); // première observation : référence, rien n'est diffusé
        annonce.observer(); // inchangé
        Thread.sleep(100);
        assertThat(canal.trames).isEmpty();

        jdbc.update("delete from run_stat_filigrane where mesure = 'fins'");
        jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values ('fins', ?, 0)",
                Timestamp.from(Instant.now().minusSeconds(3600)));
        annonce.observer();
        canal.attendre(1);
        assertThat(canal.trames).hasSize(1);
        assertThat(canal.trames.get(0)).startsWith("{\"type\":\"RUNS_UPDATED\",\"ts\":\"");

        annonce.observer(); // inchangé depuis
        jdbc.update("update run_stat_filigrane set dernier_id = 42 where mesure = 'fins'");
        annonce.observer();
        canal.attendre(2);
        assertThat(canal.trames).hasSize(2);
    }

    @Test
    void rienNEstLuSansClient() {
        AnnonceRuns annonce = new AnnonceRuns(jdbc, concentrateur, horloge, 0);
        annonce.observer();
        assertThat(annonce.empreinteMemorisee()).isNull();
    }
}
