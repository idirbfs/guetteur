package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** Schéma V31 : cible de mise à jour du superviseur et capacités de l'agent. */
@SpringBootTest
class AgentSuperviseurModeleTest {

    @Autowired AgentService agentService;
    @Autowired AgentRepository agentRepository;

    @Test
    void valeursParDefaut() {
        Agent a = agentService.creer("supv-" + System.nanoTime(), null, null, "test").agent();
        Agent relu = agentRepository.findById(a.getId()).orElseThrow();
        assertThat(relu.getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(relu.getSuperviseurMajOrdreId()).isZero();
        assertThat(relu.getSuperviseurVersionCible()).isNull();
        assertThat(relu.getSuperviseurMajMessage()).isNull();
        assertThat(relu.getSuperviseurMajModifieLe()).isNull();
        assertThat(relu.getCapacites()).isNull();
        assertThat(relu.aCapacite("maj-superviseur")).isFalse();
    }

    @Test
    void aCapaciteLitLaListe() {
        Agent a = new Agent();
        assertThat(a.aCapacite("x")).isFalse();
        a.setCapacites("  ");
        assertThat(a.aCapacite("x")).isFalse();
        a.setCapacites("maj-superviseur, autre ,");
        assertThat(a.aCapacite("maj-superviseur")).isTrue();
        assertThat(a.aCapacite("autre")).isTrue();
        assertThat(a.aCapacite("maj")).isFalse();
        assertThat(a.aCapacite(null)).isFalse();
        a.setCapacites("MAJ_SUPERVISEUR, AUTRE");
        assertThat(a.aCapacite("MAJ")).isFalse();
        assertThat(a.aCapacite("maj_superviseur")).isFalse();
        assertThat(a.aCapacite("MAJ_SUPERVISEUR")).isTrue();
        assertThat(a.aCapacite("AUTRE")).isTrue();
    }
}
