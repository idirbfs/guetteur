package com.homelab.guetteur;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.Ordonnanceur;
import com.homelab.guetteur.livestatus.Donnees;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(GuetteurProperties.class)
class ConfigurationGuetteur {

    /** Sans répertoire de configuration : les données de démonstration. */
    @Bean
    Donnees donnees(GuetteurProperties reglages) {
        return reglages.configuration().isBlank() ? new Donnees()
                : new Donnees(ChargeurConfiguration.charger(Path.of(reglages.configuration())));
    }

    @Bean(initMethod = "demarrer", destroyMethod = "close")
    @ConditionalOnBooleanProperty("guetteur.execution.active")
    Ordonnanceur ordonnanceur(GuetteurProperties reglages, Donnees donnees) {
        var e = reglages.execution();
        var ordonnanceur = new Ordonnanceur(donnees, new Executant(e.repertoiresPlugins(), e.delai()), e.paralleles());
        var journal = LoggerFactory.getLogger(Ordonnanceur.class);
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("bilan").factory())
                .scheduleAtFixedRate(() -> journal.info("30 s : {}", ordonnanceur.bilan()), 30, 30, TimeUnit.SECONDS);
        return ordonnanceur;
    }
}
