package com.homelab.app.tempsreel;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.ContextRefreshedEvent;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #172 : le relais Redis ne s'abonne au canal qu'une fois le contexte entièrement créé. Avant, l'abonnement se faisait
 * pendant la création des beans : un indice reçu de l'autre réplique créait des beans sur le fil du client Redis en même
 * temps que le fil principal, et le démarrage échouait (BeanCurrentlyInCreationException).
 */
@SpringBootTest(properties = {"scheduler.realtime.relais=redis", "scheduler.realtime.redis-hote=localhost"})
class RelaisRedisDemarrageTest {

    static final AtomicLong CONTEXTE_PRET = new AtomicLong();
    static final AtomicLong ABONNE = new AtomicLong();

    /** Canal en mémoire qui note l'instant de l'abonnement. */
    static final class CanalHorodate extends RelaisRedisTest.CanalMemoire {
        @Override
        public void abonner(java.util.function.Consumer<String> recepteur) {
            ABONNE.compareAndSet(0, System.nanoTime());
            super.abonner(recepteur);
        }
    }

    @TestConfiguration
    static class Branchement {
        @Bean
        @Primary
        CanalHorodate canalHorodate() {
            return new CanalHorodate();
        }

        @Bean
        ApplicationListener<ContextRefreshedEvent> noterContextePret() {
            return e -> CONTEXTE_PRET.compareAndSet(0, System.nanoTime());
        }
    }

    @Autowired CanalHorodate canal;

    @Test
    void lAbonnementSuitLaCreationDeTousLesBeans() {
        assertThat(canal.abonnes).as("abonné au démarrage").hasSize(1);
        assertThat(CONTEXTE_PRET.get()).isPositive();
        assertThat(ABONNE.get()).as("abonné après la création de tous les beans").isGreaterThan(CONTEXTE_PRET.get());
    }
}
