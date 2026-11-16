package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AgentPaquet;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Schéma V30 : colonnes de supervision de l'agent, paquets et leur contenu. */
@SpringBootTest
class AgentSupervisionSchemaTest {

    @Autowired AgentService agentService;
    @Autowired AgentRepository agentRepository;
    @Autowired AgentPaquetRepository paquetRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    void agentCreeADesValeursParDefaut() {
        Agent a = agentService.creer("sup-" + System.nanoTime(), null, null, "test").agent();
        Agent relu = agentRepository.findById(a.getId()).orElseThrow();
        assertThat(relu.isActifSouhaite()).isTrue();
        assertThat(relu.getMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(relu.getVersionCible()).isNull();
        assertThat(relu.isDesinstalle()).isFalse();
        assertThat(relu.isDesinstallationDemandee()).isFalse();
        assertThat(relu.isSupprimerDonnees()).isFalse();
        assertThat(relu.getMajOrdreId()).isZero();
    }

    @Test
    void paquetEtContenuSeParent() {
        AgentPaquet p = new AgentPaquet();
        p.setVersion("9.9." + System.nanoTime());
        p.setSha256("a".repeat(64));
        p.setTaille(3);
        p.setJavaMinimum(21);
        p.setCreePar("test");
        p = paquetRepository.saveAndFlush(p);
        assertThat(p.getCreeLe()).isNotNull();
        jdbc.update("insert into agent_paquet_contenu (paquet_id, contenu) values (?, ?)", p.getId(), new byte[]{1, 2, 3});
        assertThat(paquetRepository.findByVersion(p.getVersion())).isPresent();
        assertThat(paquetRepository.findAllByOrderByIdDesc()).isNotEmpty();

        paquetRepository.deleteById(p.getId());
        paquetRepository.flush();
        Integer reste = jdbc.queryForObject("select count(*) from agent_paquet_contenu where paquet_id = ?",
                Integer.class, p.getId());
        assertThat(reste).isZero();
    }
}
