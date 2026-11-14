package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.EtatAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.ClockService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** État affiché d'un agent (spec §8.3) : un test par ligne du tableau, dans l'ordre de priorité. */
@SpringBootTest
class EtatAgentTest {

    @Autowired AgentService service;
    @Autowired ClockService horloge;
    @Autowired AgentRepository agentRepository;

    /** Agent connecté (non persisté) : version 1.2.0, protocole 1, réplique connectée, dernier contact il y a 5 s. */
    private Agent enLigne() {
        Agent a = new Agent();
        a.setNom("etat-" + UUID.randomUUID());
        a.setVersion("1.2.0");
        a.setProtocole(1);
        a.setRepliqueConnectee("replique-a");
        a.setDernierContact(horloge.now().minusSeconds(5));
        a.setRunsMax(5);
        return a;
    }

    @Test
    void jamaisVuQuandAucuneVersionNAEteAnnoncee() {
        Agent a = new Agent();
        a.setNom("jamais-vu");
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.JAMAIS_VU);
    }

    @Test
    void suspenduEstPrioritaireMemeHorsLigne() {
        Agent a = enLigne();
        a.setSuspendu(true);
        a.setRepliqueConnectee(null);
        a.setDernierContact(horloge.now().minusSeconds(3600));
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.SUSPENDU);
        // et aussi quand il est en ligne, en retard de version et saturé
        a.setRepliqueConnectee("replique-a");
        a.setDernierContact(horloge.now().minusSeconds(1));
        a.setVersion("1.1.0");
        assertThat(service.etat(a, "1.2.0", 5)).isEqualTo(EtatAgent.SUSPENDU);
    }

    @Test
    void jamaisVuPasseAvantSuspendu() {
        Agent a = new Agent();
        a.setNom("neuf-suspendu");
        a.setSuspendu(true);
        assertThat(service.etat(a, null, 0)).isEqualTo(EtatAgent.JAMAIS_VU);
    }

    @Test
    void incompatibleQuandLeProtocoleConnuDiffereDuProtocoleSupporte() {
        Agent a = enLigne();
        a.setProtocole(2);
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.INCOMPATIBLE);
        // la session est fermée après le refus : l'état reste visible même sans réplique connectée
        a.setRepliqueConnectee(null);
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.INCOMPATIBLE);
    }

    @Test
    void unProtocoleInconnuNeRendPasIncompatible() {
        Agent a = enLigne();
        a.setProtocole(null);
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.EN_LIGNE);
    }

    @Test
    void horsLigneSansReplique() {
        Agent a = enLigne();
        a.setRepliqueConnectee(null);
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.HORS_LIGNE);
        assertThat(service.enLigne(a)).isFalse();
    }

    @Test
    void horsLigneAu31eSecondeEtEnLigneAu29e() {
        Agent a = enLigne();
        Instant maintenant = horloge.now();
        a.setDernierContact(maintenant.minusSeconds(31));
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.HORS_LIGNE);
        assertThat(service.enLigne(a)).isFalse();
        a.setDernierContact(maintenant.minusSeconds(29));
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.EN_LIGNE);
        assertThat(service.enLigne(a)).isTrue();
    }

    @Test
    void horsLigneSansDernierContact() {
        Agent a = enLigne();
        a.setDernierContact(null);
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.HORS_LIGNE);
    }

    @Test
    void aSurveillerQuandLaVersionEstEnRetard() {
        Agent a = enLigne();
        a.setVersion("1.1.0");
        assertThat(service.etat(a, "1.2.0", 0)).isEqualTo(EtatAgent.A_SURVEILLER);
    }

    @Test
    void aSurveillerQuandLesRunsAtteignentLeMaximum() {
        Agent a = enLigne();
        a.setRunsMax(3);
        assertThat(service.etat(a, "1.2.0", 2)).isEqualTo(EtatAgent.EN_LIGNE);
        assertThat(service.etat(a, "1.2.0", 3)).isEqualTo(EtatAgent.A_SURVEILLER);
    }

    @Test
    void enLigneSinon() {
        Agent a = enLigne();
        assertThat(service.etat(a, "1.2.0", 1)).isEqualTo(EtatAgent.EN_LIGNE);
        // aucune version de référence connue : pas de retard possible
        assertThat(service.etat(a, null, 1)).isEqualTo(EtatAgent.EN_LIGNE);
    }

    @Test
    void laComparaisonDesVersionsEstNumeriqueParSegments() {
        assertThat(AgentService.comparerVersions("1.10.0", "1.9.0")).isPositive();
        assertThat(AgentService.comparerVersions("1.9.0", "1.10.0")).isNegative();
        assertThat(AgentService.comparerVersions("1.2.0", "1.2.0")).isZero();
        assertThat(AgentService.comparerVersions("1.2", "1.2.0")).isZero();
        assertThat(AgentService.comparerVersions("2.0.0", "1.99.99")).isPositive();
        // un qualificatif (-SNAPSHOT, +build) ne change pas la comparaison numérique
        assertThat(AgentService.comparerVersions("1.2.0-SNAPSHOT", "1.2.0")).isZero();
        assertThat(AgentService.comparerVersions("1.2.1-rc1", "1.2.0")).isPositive();
    }

    @Test
    void laPlusHauteVersionVientDesAgentsEnregistres() {
        Agent bas = enregistre("9999.9.0");
        Agent haut = enregistre("9999.10.0");
        try {
            assertThat(service.plusHauteVersion()).isEqualTo("9999.10.0");
        } finally {
            agentRepository.delete(bas);
            agentRepository.delete(haut);
        }
    }

    private Agent enregistre(String version) {
        Agent a = new Agent();
        a.setNom("version-" + UUID.randomUUID());
        a.setJetonEmpreinte(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        a.setVersion(version);
        return agentRepository.save(a);
    }
}
