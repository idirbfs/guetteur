package com.homelab.app.scheduler.limites;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class LimitesProductionsTest {

    /** Horloge réglable : fait avancer le temps sans attendre. */
    static class HorlogeMobile extends Clock {
        volatile Instant maintenant = Instant.parse("2026-11-26T10:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return maintenant; }
    }

    @Autowired LimiteProductionsRepository repository;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chains;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    HorlogeMobile horloge;
    LimitesProductions limites;
    Environment env;
    Chain app;

    @BeforeEach
    void preparer() {
        SchedulerProperties props = new SchedulerProperties();
        horloge = new HorlogeMobile();
        limites = new LimitesProductions(repository, new ClockService(horloge, props), props);
        env = environments.save(new Environment("LIM" + System.nanoTime()));
        app = new Chain();
        app.setName("app");
        app.setEnvironment(env);
        app = chains.save(app);
        limites.fixerGlobal(1);
    }

    @AfterEach
    void nettoyer() {
        limites.fixerGlobal(1);
    }

    @Test
    void parDefautPlafondEtLimiteValentUn() {
        assertThat(limites.plafond(app)).isEqualTo(1);
        app.setMaxProductionsSimultanees(5);
        assertThat(limites.effective(app)).isEqualTo(1);
    }

    @Test
    void applicationPrimeSurEnvironnementPrimeSurGlobal() {
        limites.fixerGlobal(3);
        assertThat(limites.plafond(app)).isEqualTo(3);
        limites.fixerEnvironnement(env.getId(), 7);
        assertThat(limites.plafond(app)).isEqualTo(7);
        limites.fixerApplication(app.getId(), 2);
        assertThat(limites.plafond(app)).isEqualTo(2);
        limites.retirerApplication(app.getId());
        assertThat(limites.plafond(app)).isEqualTo(7);
        limites.retirerEnvironnement(env.getId());
        assertThat(limites.plafond(app)).isEqualTo(3);
    }

    @Test
    void limiteEffectiveEstLeMinimumEtLaValeurChoisieNEstPasReecrite() {
        limites.fixerGlobal(10);
        app.setMaxProductionsSimultanees(6);
        assertThat(limites.effective(app)).isEqualTo(6);
        limites.fixerGlobal(4);
        assertThat(limites.effective(app)).isEqualTo(4);
        assertThat(app.getMaxProductionsSimultanees()).isEqualTo(6);
        limites.fixerGlobal(10);
        assertThat(limites.effective(app)).isEqualTo(6);
    }

    @Test
    void ecritureDirecteEnBaseVueApresCacheMsEtEcritureDuServiceToutDeSuite() {
        assertThat(limites.plafond(app)).isEqualTo(1);
        LimiteProductions g = repository.findById(LimiteProductions.ID_GLOBAL).orElseThrow();
        g.setPlafond(9);
        repository.saveAndFlush(g);
        assertThat(limites.plafond(app)).isEqualTo(1); // encore en cache
        horloge.maintenant = horloge.maintenant.plus(Duration.ofMillis(5001));
        assertThat(limites.plafond(app)).isEqualTo(9);
        limites.fixerGlobal(2);
        assertThat(limites.plafond(app)).isEqualTo(2); // immédiat, sans attendre
    }

    @Test
    void ecritureDansUneTransactionVisibleSeulementApresLeCommit() {
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        assertThat(limites.plafond(app)).isEqualTo(1);
        tx.executeWithoutResult(s -> {
            limites.fixerGlobal(6);
            assertThat(limites.plafond(app)).isEqualTo(1); // pas de relecture avant le commit
        });
        assertThat(limites.plafond(app)).isEqualTo(6);
        // annulée : l'instantané n'est pas relu avec une valeur jamais validée
        tx.executeWithoutResult(s -> {
            limites.fixerGlobal(9);
            s.setRollbackOnly();
        });
        assertThat(limites.plafond(app)).isEqualTo(6);
    }
}
