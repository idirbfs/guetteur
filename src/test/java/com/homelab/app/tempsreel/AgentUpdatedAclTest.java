package com.homelab.app.tempsreel;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code AGENT_UPDATED} : trame {@code {type, agentId, ts}} et filtre d'accès (aucune application). */
class AgentUpdatedAclTest {

    private static SessionTempsReel session(Set<String> acces) {
        Executor direct = Runnable::run;
        return new SessionTempsReel("s", null, acces, null, 10, direct, (s, r) -> { });
    }

    private final EvenementTempsReel evenement = EvenementTempsReel.agent(42L).avecTs(Instant.parse("2026-11-14T10:00:00Z"));

    @Test
    void laTrameNePorteQueTypeAgentIdEtTs() {
        assertThat(evenement.versJson()).isEqualTo("{\"type\":\"AGENT_UPDATED\",\"agentId\":42,\"ts\":\"2026-11-14T10:00:00Z\"}");
    }

    @Test
    void visibleDesSessionsSansRestrictionSeulement() {
        assertThat(session(Set.of("*")).accepte(evenement)).isTrue();
        assertThat(session(Set.of("APP")).accepte(evenement)).isFalse();
        assertThat(session(Set.of()).accepte(evenement)).isFalse();
    }

    @Test
    void l_abonnementParChaineNeFiltrePasLesAgents() {
        SessionTempsReel s = session(Set.of("*"));
        s.abonner(Set.of(1L));
        assertThat(s.accepte(evenement)).isTrue();
    }
}
