package com.homelab.app;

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
}
