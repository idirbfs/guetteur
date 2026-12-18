package com.homelab.guetteur;

import com.homelab.guetteur.distant.Tls;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.versionnee.Activateur;
import com.homelab.guetteur.versionnee.Cheffe;
import com.homelab.guetteur.versionnee.DepotVersions;
import com.homelab.guetteur.versionnee.JetonsApplications;
import com.homelab.guetteur.versionnee.Materialiseur;
import com.homelab.guetteur.versionnee.Scrutateur;
import com.homelab.guetteur.versionnee.ServeurConfiguration;
import com.homelab.guetteur.versionnee.Suiveur;
import com.homelab.guetteur.versionnee.ValidateurEnsemble;
import com.homelab.guetteur.versionnee.ValidationEnsemble;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * La configuration versionnée en base : le NAS est scruté, chaque état devient un lot, un ensemble actif est écrit en base
 * et suivi par toutes les instances. Absente tant que {@code guetteur.versionnee.racine} est vide.
 */
@Configuration
@ConditionalOnExpression("!'${guetteur.versionnee.racine:}'.isEmpty()")
class ConfigurationVersionnee {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigurationVersionnee.class);
    private static final String CLE_CHEFFE = "guetteur:configuration:chef";
    private static final Duration DUREE_VERROU = Duration.ofSeconds(15);
    private static final Duration ATTENTE_AMORCAGE = Duration.ofMinutes(2);

    /** La connexion à la base, propre à cette fonction (tables communes à toutes les instances, sans réplica). */
    static final class BaseConfiguration implements DisposableBean {
        private final Base base;

        BaseConfiguration(Base base) {
            this.base = base;
        }

        @Override
        public void destroy() {
            base.close();
        }
    }

    @Bean
    BaseConfiguration baseConfiguration(GuetteurProperties reglages) {
        var b = reglages.base();
        if (b.url().isBlank()) {
            throw new IllegalStateException("guetteur.versionnee.racine exige guetteur.base.url : les versions de la"
                    + " configuration doivent survivre à l'arrêt et être communes aux instances");
        }
        if (reglages.partage().total() > 1 && reglages.redis().url().isBlank()) {
            throw new IllegalStateException("guetteur.versionnee.racine avec guetteur.partage.total > 1 exige"
                    + " guetteur.redis.url : une seule instance doit scruter le NAS");
        }
        return new BaseConfiguration(new Base(b.url(), b.utilisateur(), b.motDePasse()));
    }

    @Bean
    DepotVersions depotVersions(BaseConfiguration base) {
        return new DepotVersions(base.base);
    }

    @Bean
    Materialiseur materialiseur(DepotVersions depot) {
        return new Materialiseur(depot);
    }

    @Bean(destroyMethod = "close")
    Cheffe cheffe(GuetteurProperties reglages) {
        return new Cheffe(reglages.redis().url(), CLE_CHEFFE, DUREE_VERROU);
    }

    /** La vérification de Guetteur, appliquée à un ensemble écrit dans un répertoire temporaire. */
    @Bean
    ValidationEnsemble validationEnsemble(Materialiseur materialiseur, GuetteurProperties reglages) {
        return new ValidateurEnsemble(materialiseur, chemin -> {
            var sortie = new ByteArrayOutputStream();
            int code = Verification.executer(chemin, new PrintStream(sortie, true, StandardCharsets.UTF_8),
                    reglages.partage().total(), reglages.partage().dynamique());
            return code == 0 ? Optional.empty() : Optional.of(sortie.toString(StandardCharsets.UTF_8).strip());
        });
    }

    @Bean
    Scrutateur scrutateur(GuetteurProperties reglages, DepotVersions depot, ValidationEnsemble validation, Cheffe cheffe) {
        return new Scrutateur(Path.of(reglages.versionnee().racine()), depot, validation, cheffe,
                ConfigurationVersionnee::maintenant, reglages.versionnee().annonce());
    }

    @Bean
    Activateur activateur(DepotVersions depot, ValidationEnsemble validation, Cheffe cheffe) {
        return new Activateur(depot, validation, cheffe, ConfigurationVersionnee::maintenant);
    }

    /**
     * Le suivi de l'ensemble actif. À sa création, une base sans ensemble est amorcée par la cheffe (scrutation sans
     * attente de stabilité, puis activation) ; les autres instances attendent son résultat.
     */
    @Bean
    Suiveur suiveur(GuetteurProperties reglages, DepotVersions depot, Materialiseur materialiseur, Scrutateur scrutateur,
            Activateur activateur, Cheffe cheffe) {
        var v = reglages.versionnee();
        Path locale = v.locale().isBlank() ? Path.of(System.getProperty("java.io.tmpdir"), "guetteur-configuration")
                : Path.of(v.locale());
        var suiveur = new Suiveur(depot, materialiseur, locale);
        suiveur.amorcer(ATTENTE_AMORCAGE, () -> {
            if (cheffe.getAsBoolean()) {
                scrutateur.scruter(false);
                activateur.activer();
            }
        });
        return suiveur;
    }

    /** Les trois tâches périodiques, lancées une fois l'application démarrée. */
    @Bean
    ApplicationRunner tachesConfigurationVersionnee(GuetteurProperties reglages, Scrutateur scrutateur,
            Activateur activateur, Suiveur suiveur) {
        var v = reglages.versionnee();
        return arguments -> {
            repeter("config-scrutation", () -> scrutateur.scruter(true), v.scrutation());
            repeter("config-activation", activateur::activer, v.activation());
            repeter("config-suivi", suiveur::verifier, v.suivi());
        };
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("${guetteur.versionnee.port:0} > 0")
    ServeurConfiguration serveurConfiguration(GuetteurProperties reglages, DepotVersions depot) {
        var v = reglages.versionnee();
        if (v.jetons().isBlank()) {
            throw new IllegalStateException("guetteur.versionnee.port exige guetteur.versionnee.jetons");
        }
        boolean local;
        try {
            local = InetAddress.getByName(v.adresse()).isLoopbackAddress();
        } catch (UnknownHostException e) {
            throw new IllegalStateException("guetteur.versionnee.adresse illisible : " + v.adresse(), e);
        }
        if (!local && v.magasin().isBlank()) {
            throw new IllegalStateException("guetteur.versionnee.adresse hors de la boucle locale exige"
                    + " guetteur.versionnee.magasin (TLS)");
        }
        var serveur = new ServeurConfiguration(depot, JetonsApplications.lire(Path.of(v.jetons())),
                ConfigurationVersionnee::maintenant, v.annonce());
        serveur.demarrer(new InetSocketAddress(v.adresse(), v.port()),
                v.magasin().isBlank() ? null : Tls.serveur(Path.of(v.magasin()), v.motDePasse()));
        return serveur;
    }

    private static long maintenant() {
        return Instant.now().getEpochSecond();
    }

    private static void repeter(String nom, Runnable tache, Duration periode) {
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(nom).factory())
                .scheduleAtFixedRate(() -> {
                    try {
                        tache.run();
                    } catch (RuntimeException e) {
                        // une exception arrêterait la répétition sans bruit
                        LOG.error("Tâche {} en échec", nom, e);
                    }
                }, periode.toMillis(), periode.toMillis(), TimeUnit.MILLISECONDS);
    }
}
