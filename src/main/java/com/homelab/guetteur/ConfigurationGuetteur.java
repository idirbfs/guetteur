package com.homelab.guetteur;

import com.homelab.guetteur.alerte.Dependances;
import com.homelab.guetteur.alerte.Fraicheur;
import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.alerte.Oscillations;
import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.Ordonnanceur;
import com.homelab.guetteur.execution.SurveillanceZones;
import com.homelab.guetteur.distant.Jeton;
import com.homelab.guetteur.distant.ServeurWorkers;
import com.homelab.guetteur.distant.Tls;
import java.io.IOException;
import java.net.InetSocketAddress;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.suivi.CommandesExternes;
import com.homelab.guetteur.suivi.Journal;
import com.homelab.guetteur.suivi.MagasinRedis;
import com.homelab.guetteur.suivi.Sauvegarde;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import com.homelab.guetteur.suivi.Suivi;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.mesures.Mesures;
import java.net.URI;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import java.util.ArrayList;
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
        if (reglages.configuration().isBlank()) {
            return new Donnees();
        }
        var chargee = ChargeurConfiguration.charger(Path.of(reglages.configuration()));
        int total = reglages.partage().total();
        if (total <= 1) {
            return new Donnees(chargee);
        }
        int indice = indicePartage(reglages);
        var restreinte = Partage.restreindre(chargee, indice, total);
        LoggerFactory.getLogger(ConfigurationGuetteur.class).info("Partage : réplica {} sur {}, {} hôtes sur {}, {} services sur {}",
                indice, total, restreinte.hotes().size(), chargee.hotes().size(), restreinte.services().size(),
                chargee.services().size());
        return new Donnees(restreinte);
    }

    private static String cleRedis(GuetteurProperties reglages) {
        int total = reglages.partage().total();
        return Partage.cleRedis(reglages.redis().cle(), total, total <= 1 ? 0 : indicePartage(reglages));
    }

    /** L'indice de ce réplica ; {@code auto} lit l'ordinal du nom d'hôte (le pod d'un StatefulSet). */
    private static int indicePartage(GuetteurProperties reglages) {
        var partage = reglages.partage();
        String nom = System.getenv("HOSTNAME");
        if (nom == null) {
            try {
                nom = java.net.InetAddress.getLocalHost().getHostName();
            } catch (java.net.UnknownHostException e) {
                nom = "";
            }
        }
        return Partage.indice(partage.indice(), nom, partage.total());
    }

    /** Relit les états avant tout le reste : le suivi et les notifications en dépendent. */
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("!'${guetteur.redis.url:}'.isEmpty()")
    Sauvegarde sauvegarde(GuetteurProperties reglages, Donnees donnees) {
        var redis = reglages.redis();
        var sauvegarde = new Sauvegarde(new MagasinRedis(redis.url(), cleRedis(reglages)), donnees);
        repeter("sauvegarde", sauvegarde::ecrire, 1);
        return sauvegarde;
    }

    @Bean(destroyMethod = "close")
    Base base(GuetteurProperties reglages) {
        var b = reglages.base();
        int total = reglages.partage().total();
        int indice = total <= 1 ? 0 : indicePartage(reglages);
        return b.url().isBlank() ? Base.memoire(java.util.UUID.randomUUID().toString(), indice, total)
                : new Base(b.url(), b.utilisateur(), b.motDePasse(), indice, total);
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
    Suivi suivi(Base base, Donnees donnees, Journal journal, ObjectProvider<Sauvegarde> sauvegarde) {
        sauvegarde.getIfAvailable();
        var suivi = new Suivi(base, donnees, ConfigurationGuetteur::maintenant, journal);
        repeter("tic", suivi::tic, 1);
        repeter("periodes", () -> donnees.actualiserPeriodes(LocalDateTime.now()), 30);
        return suivi;
    }

    @Bean
    Executant executant(GuetteurProperties reglages) {
        return new Executant(reglages.execution().repertoiresPlugins(), reglages.execution().delai(),
                reglages.execution().nrpeInterne());
    }

    @Bean
    Notificateur notificateur(Base base, Donnees donnees, Journal journal, Suivi suivi, Executant executant) {
        var notificateur = new Notificateur(base, donnees, journal, executant, ConfigurationGuetteur::maintenant,
                LocalDateTime::now);
        suivi.surArret((cible, type) -> notificateur.annoncer(cible, type, "", ""));
        repeter("envoi", notificateur::envoyer, 2);
        return notificateur;
    }

    @Bean
    Dependances dependances(Donnees donnees, Notificateur notificateur) {
        var dependances = new Dependances(donnees);
        notificateur.bloquerSi(dependances::bloqueNotification);
        return dependances;
    }

    @Bean
    Traitement traitement(Donnees donnees, Journal journal, Suivi suivi, Notificateur notificateur,
            Dependances dependances, GuetteurProperties reglages) {
        var oscillations = new Oscillations(donnees, (cible, type) -> {
            journal.oscillation(cible, type.equals("FLAPPINGSTART"));
            notificateur.annoncer(cible, type, "", "");
        });
        // dans cet ordre : le journal d'abord ; le suivi lève les acquittements et l'oscillation est connue
        // avant la notification
        var observateurs = new ArrayList<Traitement.Observateur>(List.of(journal, suivi, oscillations, notificateur));
        if (!reglages.mesures().url().isBlank()) {
            var mesures = new Mesures(URI.create(reglages.mesures().url()));
            mesures.lier(donnees, reglages.mesures().graphe());
            repeter("mesures", mesures::envoyer, 2);
            observateurs.add(mesures);
        }
        var traitement = new Traitement(ConfigurationGuetteur::maintenant, observateurs);
        traitement.injoignableSi(dependances::injoignable);
        return traitement;
    }

    @Bean
    CommandesExternes commandesExternes(Donnees donnees, Suivi suivi, Journal journal, Traitement traitement,
            Notificateur notificateur, ObjectProvider<Ordonnanceur> ordonnanceur, GuetteurProperties reglages,
            ConfigurableApplicationContext contexte) {
        var commandes = new CommandesExternes(donnees, suivi, journal, traitement,
                (cible, quand, force) -> ordonnanceur.ifAvailable(o -> o.relancer(cible, quand, force)));
        commandes.avecNotifications(notificateur);
        commandes.surRedemarrage(() -> redemarrer(reglages, contexte));
        return commandes;
    }

    /** Une configuration refusée laisse tourner l'ancienne. */
    private static void redemarrer(GuetteurProperties reglages, ConfigurableApplicationContext contexte) {
        var raison = new ByteArrayOutputStream();
        if (!reglages.configuration().isBlank() && Verification.executer(Path.of(reglages.configuration()),
                new PrintStream(raison, true, StandardCharsets.UTF_8), reglages.partage().total()) != 0) {
            LoggerFactory.getLogger(ConfigurationGuetteur.class).error("Redémarrage refusé. {}",
                    raison.toString(StandardCharsets.UTF_8).strip());
            return;
        }
        // hors du fil de la connexion Livestatus, que l'arrêt va fermer
        new Thread(() -> System.exit(SpringApplication.exit(contexte, () -> GuetteurApplication.REDEMARRER)),
                "redemarrage").start();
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

    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("${guetteur.workers.port:0} > 0")
    ServeurWorkers serveurWorkers(GuetteurProperties reglages) throws IOException {
        var w = reglages.workers();
        if (w.jetons().isBlank()) {
            throw new IllegalStateException("guetteur.workers.port exige guetteur.workers.jetons");
        }
        return new ServeurWorkers(new InetSocketAddress(w.adresse(), w.port()),
                w.magasin().isBlank() ? null : Tls.serveur(Path.of(w.magasin()), w.motDePasse()),
                Jeton.lire(Path.of(w.jetons())), reglages.execution().delai());
    }

    @Bean(initMethod = "demarrer", destroyMethod = "close")
    @ConditionalOnBooleanProperty("guetteur.execution.active")
    Ordonnanceur ordonnanceur(GuetteurProperties reglages, Donnees donnees, Traitement traitement,
            Executant executant, Dependances dependances, ObjectProvider<ServeurWorkers> serveurWorkers) {
        var ordonnanceur = new Ordonnanceur(donnees, executant, traitement, reglages.execution().paralleles(),
                reglages.execution().parallelesReseau());
        ordonnanceur.suspendreSi(dependances::bloqueControle);
        serveurWorkers.ifAvailable(serveur -> {
            ordonnanceur.deporter(serveur);
            // première vérification après 15 s : le temps pour les workers de se connecter
            repeter("zones", new SurveillanceZones(donnees, serveur::workers, traitement,
                    reglages.workers().temoin(), ConfigurationGuetteur::maintenant)::verifier, 15);
        });
        var fraicheur = new Fraicheur(donnees, ordonnanceur, ConfigurationGuetteur::maintenant);
        repeter("fraicheur", fraicheur::verifier, 15);
        var journal = LoggerFactory.getLogger(Ordonnanceur.class);
        repeter("bilan", () -> journal.info("30 s : {}", ordonnanceur.bilan()), 30);
        return ordonnanceur;
    }
}
