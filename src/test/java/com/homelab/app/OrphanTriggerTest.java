package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.scheduler.TriggerScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un déclencheur dont la chaîne n'existe plus (suppression de chaîne, données héritées) ne doit pas
 * empêcher les autres déclencheurs de produire pendant le même tick.
 */
@SpringBootTest
class OrphanTriggerTest {

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void unDeclencheurOrphelinNeBloquePasLesAutres() {
        Application app = new Application();
        app.setCode("ORPHAN-TRIGGER");
        app.setName("Déclencheur orphelin");
        app = applicationRepository.save(app);

        Chain saine = new Chain();
        saine.setApplication(app);
        saine.setName("chaine-saine");
        saine = chainRepository.save(saine);

        Instant maintenant = Instant.now();
        // créé en premier : traité en premier par le tick
        triggerRepository.save(declencheurCron(999_999L, maintenant));
        triggerRepository.save(declencheurCron(saine.getId(), maintenant));

        triggerScheduler.computeProductions(maintenant);

        Long idSaine = saine.getId();
        assertThat(productionRepository.findAll().stream()
                .map(Production::getChain).filter(c -> c != null && idSaine.equals(c.getId())))
                .as("la chaîne saine doit produire malgré le déclencheur orphelin traité avant elle")
                .isNotEmpty();
    }

    /** CRON à la minute, rattrapage du dernier créneau : un créneau est dû à chaque tick. */
    private static JobTrigger declencheurCron(Long chainId, Instant maintenant) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(chainId);
        t.setScheduleType(ScheduleType.CRON);
        t.setCronExpression("0 * * * * *");
        t.setCatchUpPolicy(CatchUpPolicy.LATEST);
        t.setProductionDateOffset(0);
        t.setEnabled(true);
        t.setLastFiredAt(maintenant.minus(Duration.ofMinutes(5)));
        return t;
    }
}
