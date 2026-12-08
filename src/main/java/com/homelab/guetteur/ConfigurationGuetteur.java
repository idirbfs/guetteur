package com.homelab.guetteur;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.Ordonnanceur;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.suivi.CommandesExternes;
import com.homelab.guetteur.suivi.Journal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import com.homelab.guetteur.suivi.Suivi;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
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

    @Bean(destroyMethod = "close")
    Base base(GuetteurProperties reglages) {
        var b = reglages.base();
        return b.url().isBlank() ? Base.memoire() : new Base(b.url(), b.utilisateur(), b.motDePasse());
    }

    @Bean
    Journal journal(Base base, Donnees donnees, GuetteurProperties reglages) {
        var journal = new Journal(base, donnees, ConfigurationGuetteur::maintenant);
        var jour = new AtomicReference<>(LocalDate.now());
        repeter("journal", () -> {
            var aujourdhui = LocalDate.now();
            if (!aujourdhui.equals(jour.getAndSet(aujourdhui))) {
                journal.etatsCourants();
                journal.purger(reglages.conservationJours());
            }
        }, 30);
        return journal;
    }

    @Bean
    Suivi suivi(Base base, Donnees donnees, Journal journal) {
        var suivi = new Suivi(base, donnees, ConfigurationGuetteur::maintenant, journal);
        repeter("tic", suivi::tic, 1);
        repeter("periodes", () -> donnees.actualiserPeriodes(LocalDateTime.now()), 30);
        return suivi;
    }

    @Bean
    Traitement traitement(Journal journal, Suivi suivi) {
        return new Traitement(ConfigurationGuetteur::maintenant, List.of(journal, suivi));
    }

    @Bean
    CommandesExternes commandesExternes(Donnees donnees, Suivi suivi, Journal journal, Traitement traitement,
            ObjectProvider<Ordonnanceur> ordonnanceur) {
        return new CommandesExternes(donnees, suivi, journal, traitement,
                (cible, quand, force) -> ordonnanceur.ifAvailable(o -> o.relancer(cible, quand, force)));
    }

    private static long maintenant() {
        return Instant.now().getEpochSecond();
    }

    private static void repeter(String nom, Runnable tache, int secondes) {
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(nom).factory())
                .scheduleAtFixedRate(() -> {
                    try {
                        tache.run();
                    } catch (RuntimeException ex) {
                        // une exception arrêterait la répétition sans bruit
                        LoggerFactory.getLogger(ConfigurationGuetteur.class).error("Tâche {} en échec", nom, ex);
                    }
                }, secondes, secondes, TimeUnit.SECONDS);
    }

    @Bean(initMethod = "demarrer", destroyMethod = "close")
    @ConditionalOnBooleanProperty("guetteur.execution.active")
    Ordonnanceur ordonnanceur(GuetteurProperties reglages, Donnees donnees, Traitement traitement) {
        var e = reglages.execution();
        var ordonnanceur = new Ordonnanceur(donnees, new Executant(e.repertoiresPlugins(), e.delai()), traitement,
                e.paralleles());
        var journal = LoggerFactory.getLogger(Ordonnanceur.class);
        repeter("bilan", () -> journal.info("30 s : {}", ordonnanceur.bilan()), 30);
        return ordonnanceur;
    }
}
