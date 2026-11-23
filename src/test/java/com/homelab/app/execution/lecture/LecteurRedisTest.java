package com.homelab.app.execution.lecture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Vues et entités du lecteur en mode redis (magasin en mémoire) : mêmes JSON que les entités de postgres. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
@Transactional
class LecteurRedisTest {

    @Autowired LecteurExecutions lecteur;
    @Autowired JeuDeParite jeux;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired ObjectMapper json;

    @BeforeEach
    @AfterEach
    void vider() {
        jeux.viderLeMagasin();
    }

    @Test
    void leModeRedisActiveLeLecteurRedis() {
        assertThat(lecteur).isInstanceOf(LecteurRedis.class);
        assertThat(lecteur.actif()).isTrue();
    }

    @Test
    void magasinVideNeRendRien() {
        assertThat(lecteur.productions(Set.of())).isEmpty();
        assertThat(lecteur.production(42)).isEmpty();
    }

    @Test
    void vuesDesProductionsAvecNomsEtChamps() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        jeux.verserDansLeMagasin(j);

        List<ProductionVue> vues = lecteur.productions(Set.of(j.a.getId(), j.b.getId()));
        assertThat(vues).hasSize(7);
        Production p1 = j.production(j.a.getName() + "|2026-11-21|0");
        ProductionVue v1 = vues.stream().filter(v -> v.id() == p1.getId()).findFirst().orElseThrow();
        assertThat(v1.chaine()).isEqualTo(j.a.getName());
        assertThat(v1.environnementCode()).isEqualTo(j.env.getCode());
        assertThat(v1.environnementId()).isEqualTo(j.env.getId());
        assertThat(v1.statut()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(v1.enErreur()).isTrue();
        assertThat(v1.messageErreur()).isEqualTo("erreur applicative");
        assertThat(v1.debut()).isEqualTo(p1.getStartedAt());
        assertThat(v1.fin()).isEqualTo(p1.getEndedAt());
        RunVue r11 = v1.runs().stream().filter(r -> r.id() == j.runs.get("r11").getId()).findFirst().orElseThrow();
        assertThat(r11.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r11.tentative()).isEqualTo(2);
        assertThat(r11.code()).isEqualTo(2);
        assertThat(r11.retardMs()).isEqualTo(120L);
        assertThat(r11.instance()).isEqualTo("pod-a");
        assertThat(r11.dureeMs()).isEqualTo(60_000L);
        assertThat(r11.details()).isEqualTo("échec : boom");
        // un champ que le hash ne porte pas (pas encore écrit par les autres lots) vaut son défaut
        assertThat(r11.prochainEssai()).isNull();
        assertThat(r11.agentId()).isNull();
        assertThat(r11.force()).isFalse();
        RunVue r31 = lecteur.production(j.production(j.a.getName() + "|2026-11-23|0").getId()).orElseThrow().runs().stream()
                .filter(r -> r.id() == j.runs.get("r31").getId()).findFirst().orElseThrow();
        assertThat(r31.force()).isTrue();
        assertThat(lecteur.productions(Set.of(j.b.getId()))).hasSize(4);
    }

    @Test
    void entitesDeProductionEtDeRunsDeMemeJsonQuePostgres() throws Exception {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        List<JsonNode> attenduProductions = new ArrayList<>();
        List<JsonNode> attenduRuns = new ArrayList<>();
        for (Production p : j.productions) {
            attenduProductions.add(json.valueToTree(productions.findById(p.getId()).orElseThrow()));
            attenduRuns.add(json.valueToTree(runs.findByProductionId(p.getId())));
        }
        jeux.verserDansLeMagasin(j);
        jeux.viderPostgres(j);

        for (int i = 0; i < j.productions.size(); i++) {
            ProductionVue v = lecteur.production(j.productions.get(i).getId()).orElseThrow();
            assertThat(json.valueToTree(lecteur.entite(v)).toString()).isEqualTo(attenduProductions.get(i).toString());
            assertThat(json.valueToTree(lecteur.entitesDesRuns(v)).toString()).isEqualTo(attenduRuns.get(i).toString());
        }
        Run r34 = j.runs.get("r34");
        assertThat(r34.getAgentId()).isNotNull();
    }

    @Test
    void nomsDesJobsEtDesAgents() {
        JeuDeParite.Jeu j = jeux.creerEnPostgres();
        assertThat(lecteur.nomsDesJobs(j.jobs.values().stream().map(x -> x.getId()).toList()))
                .containsEntry(j.jobs.get("shella").getId(), j.jobs.get("shella").getName());
        assertThat(lecteur.nomsDesAgents(List.of(j.agent.getId()))).containsEntry(j.agent.getId(), j.agent.getNom());
        assertThat(lecteur.nomsDesJobs(List.of())).isEmpty();
    }
}
