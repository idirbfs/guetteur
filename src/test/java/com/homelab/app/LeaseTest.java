package com.homelab.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** Test de chaos #2 — lease de leader (multi-instance simulée). */
@SpringBootTest
class LeaseTest {

    @Autowired
    com.homelab.app.scheduler.LeaseService leaseService;

    @Autowired
    com.homelab.app.scheduler.ClockService clockService;

    @Autowired
    com.homelab.app.repository.EngineLeaseRepository leaseRepository;

    @BeforeEach
    void leaseLibre() {
        leaseRepository.deleteAll(); // chaque test part sans porteur (un test laisse le lease à une autre instance)
    }

    @AfterEach
    void rendreLeLease() {
        // contexte Spring partagé : un lease valide laissé à « autre-instance-2 » bloquerait le moteur des tests suivants
        leaseRepository.deleteAll();
    }

    @Test
    void sameHolderPeutRencarderLelease() {
        assertThat(leaseService.acquireEngineTick(90000)).isTrue();
        // re-ticket par le même holder : toujours vrai
        assertThat(leaseService.acquireEngineTick(90000)).isTrue();
        // l'epoch grandit à chaque re-prise
        var state = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        assertThat(state.getEpoch()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void uneInstancePerdueNeVoitPlusLeLeaseExpire() {
        assertThat(leaseService.acquireEngineTick(90000)).isTrue();
        // on simule un lease périmé en fixant expires_at à T-2h et un autre holder
        var lease = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        lease.setExpiresAt(clockService.now().minusSeconds(7200));
        lease.setHolder("autre-instance-1");
        leaseRepository.save(lease);
        // une "autre instance" prétend :
        // le acquire du même holder courant (notre instanceId) doit RÉUSSIR parce
        // que expires_at est derrière le now (le lease est périmé), et l'epoch s'incrémente
        boolean ok = leaseService.acquireEngineTick(90000);
        assertThat(ok).isTrue();
        var state = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        assertThat(state.getHolder()).isNotEqualTo("autre-instance-1");
        assertThat(state.getEpoch()).isGreaterThan(lease.getEpoch());
    }

    @Test
    void unLeaseValideDetenuParUneAutreInstanceNEstJamaisEcrase() {
        assertThat(leaseService.acquireEngineTick(90000)).isTrue();
        // une autre réplique détient le lease, encore valide
        var lease = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        lease.setHolder("autre-instance-2");
        lease.setEpoch(42L);
        lease.setExpiresAt(clockService.now().plusSeconds(60));
        leaseRepository.save(lease);

        // notre instance ne doit ni l'obtenir ni écraser le porteur (régression : save() faisait un merge)
        assertThat(leaseService.acquireEngineTick(90000)).isFalse();
        assertThat(leaseService.acquireEngineTick(90000)).isFalse();
        var state = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        assertThat(state.getHolder()).isEqualTo("autre-instance-2");
        assertThat(state.getEpoch()).isEqualTo(42L);
    }

    @Test
    void sansLigneLaPremiereInstanceCreeLeLease() {
        leaseRepository.deleteAll();
        assertThat(leaseService.acquireEngineTick(90000)).isTrue();
        var state = leaseRepository.findByLeaseName(com.homelab.app.scheduler.LeaseService.ENGINE_TICK).orElseThrow();
        assertThat(state.getHolder()).isEqualTo(leaseService.instanceId());
        assertThat(state.getEpoch()).isEqualTo(1L);
    }
}
