package com.homelab.app.execution.lecture;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.scheduler.CompteursExploitationService;
import com.homelab.app.scheduler.ExpectedDurationService;
import com.homelab.app.scheduler.MetriquesParallelisme;
import com.homelab.app.scheduler.PlanningService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compteurs d'exploitation, planning, durée prévue et parallélisme en mode redis : même réponse que postgres, que les
 * lignes soient dans l'archive seule, dans le magasin seul, ou dans les deux (le magasin l'emporte, sans doublon).
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire", "scheduler.moteur.lecture-cache-ms=0"})
@Transactional
class LecturesEcransPariteTest {

    @Autowired CompteursExploitationService compteurs;
    @Autowired PlanningService planning;
    @Autowired ExpectedDurationService duree;
    @Autowired LecteurExecutions lecteur;
    @Autowired com.homelab.app.web.MonitoringController monitoring;
    @Autowired com.homelab.app.repository.RunRepository runRepository;
    @Autowired com.homelab.app.repository.JobRepository jobRepository;
    @Autowired com.homelab.app.repository.ProductionRepository productionRepository;
    final MeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    @Autowired JeuDeParite jeux;
    @Autowired AppAuth auth;
    @Autowired ObjectMapper json;

    @BeforeEach
    @AfterEach
    void vider() {
        jeux.viderLeMagasin();
    }

    private String instantane(JeuDeParite.Jeu j) {
        return instantane(j, true);
    }

    /** Durées prévues : lues dans l'archive seule (jamais un parcours du magasin à chaque fin de run) ; hors parité magasin seul. */
    private String instantane(JeuDeParite.Jeu j, boolean avecDurees) {
        AppAuth.Acces tout = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        return json.valueToTree(compteurs.calculer(tout, true, JeuDeParite.D)).toString()
                + json.valueToTree(planning.plan(7)).toString()
                + (avecDurees ? j.jobs.values().stream().map(job -> duree.stats(job.getId()).toString()).toList() : "");
    }

    private String ecransProductions(JeuDeParite.Jeu j) {
        StringBuilder sb = new StringBuilder();
        java.util.function.Function<Object, String> js = o -> json.valueToTree(o).toString();
        sb.append(js.apply(monitoring.productions(null, j.a.getId(), null, null, null, null, null, null, null)));
        sb.append(js.apply(monitoring.productions(JeuDeParite.D, null, null, null, null, null, null, null, null)));
        sb.append(js.apply(monitoring.productions(null, null, 0, 3, null, null, null, j.env.getId(), null)));
        sb.append(js.apply(monitoring.productions(null, null, 1, 3, null, null, null, j.env.getId(), null)));
        sb.append(js.apply(monitoring.productions(null, null, 0, 10, com.homelab.app.domain.ProductionStatus.DONE_OK, null, null, null, "par-b")));
        sb.append(js.apply(monitoring.summary(JeuDeParite.D)));
        sb.append(js.apply(monitoring.summary(JeuDeParite.D.minusDays(1))));
        j.productions.forEach(p -> sb.append(js.apply(monitoring.runs(p.getId()))));
        return sb.toString();
    }

    @Test
    void listesDeProductionsIdentiquesAPostgres() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        String attendu = ecransProductions(j);
        jeux.verserDansLeMagasin(j);
        assertThat(ecransProductions(j)).isEqualTo(attendu);
        jeux.viderPostgres(j);
        assertThat(ecransProductions(j)).isEqualTo(attendu);
    }

    @Test
    void compteursPlanningEtDureeIdentiquesAPostgres() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        String attendu = instantane(j);
        assertThat(attendu).contains("\"datesNonBasculees\"");
        jeux.verserDansLeMagasin(j); // dans les deux : le magasin masque l'archive, rien n'est compté deux fois
        assertThat(instantane(j)).isEqualTo(attendu);
        String sansDurees = instantane(j, false);
        jeux.viderPostgres(j); // magasin seul
        assertThat(instantane(j, false)).isEqualTo(sansDurees);
    }

    @Test
    void parallelismeLitLeMagasinSeul() {
        MetriquesParallelisme parallelisme = new MetriquesParallelisme(registry, runRepository, jobRepository, productionRepository, lecteur);
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        parallelisme.rafraichir();
        assertThat(registry.get("scheduler_runs_en_cours").tag("type", "HTTP").tag("statut", "RUNNING").gauge().value()).isZero();
        jeux.verserDansLeMagasin(j);
        jeux.viderPostgres(j);
        parallelisme.rafraichir();
        // mode redis : compteurs O(1) du magasin, RUNNING sous type=TOUS (deux runs RUNNING du jeu : HTTP et AGENT)
        assertThat(registry.get("scheduler_runs_en_cours").tag("type", "TOUS").tag("statut", "RUNNING").gauge().value()).isEqualTo(2);
        assertThat(registry.get("scheduler_productions_en_cours").tag("statut", "RUNNING").gauge().value()).isPositive();
    }
}
