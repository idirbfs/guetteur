package com.homelab.guetteur;

import com.homelab.guetteur.distant.ProgrammeWorker;
import com.homelab.guetteur.execution.ClientNrpe;
import com.homelab.guetteur.secours.Verrou;
import java.nio.file.Path;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class GuetteurApplication {

    /** Le processus se termine avec ce code pour être relancé par son lanceur. */
    static final int REDEMARRER = 75;

    /** Le verrou de l'instance de secours, quand elle est active ; lu par les métriques. */
    private static volatile Verrou verrouSecours;

    static Verrou verrouSecours() {
        return verrouSecours;
    }

    /**
     * À appeler avant tout le reste : le JDK lit {@code jdk.tls.disabledAlgorithms} une seule fois, au premier usage de TLS dans le
     * processus, et NRPE a besoin que « anon » n'y figure plus. N'importe quel usage de TLS qui passe avant (le pilote PostgreSQL face à
     * un serveur qui accepte TLS, un {@code HttpClient}) rend tous les contrôles NRPE impossibles : « No appropriate protocol ».
     */
    static void preparerTls() {
        ClientNrpe.autoriserTlsAnonyme();
    }

    public static void main(String[] args) {
        preparerTls();
        // --verifier RÉPERTOIRE [TOTAL [dynamique]] : TOTAL réplicas (guetteur.partage.total), 1 par défaut ; dynamique :
        // guetteur.partage.mode=dynamique
        if (args.length >= 2 && args.length <= 4 && "--verifier".equals(args[0])) {
            System.exit(Verification.executer(Path.of(args[1]), System.out, args.length >= 3 ? Integer.parseInt(args[2]) : 1,  // NOSONAR S1147 S106 : outil en ligne de commande, le code de sortie est le résultat
                    args.length == 4 && "dynamique".equals(args[3])));
        }
        if (args.length > 0 && "--worker".equals(args[0])) {
            System.exit(ProgrammeWorker.executer(args, System.out));  // NOSONAR S1147 S106 : programme worker en ligne de commande, le code de sortie est le résultat
        }
        var application = new SpringApplication(GuetteurApplication.class);
        // avant de créer quoi que ce soit : ni port ouvert ni contrôle tant qu'une autre instance travaille
        application.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) evenement ->
                prendreLaMain(Binder.get(evenement.getEnvironment())
                        .bindOrCreate("guetteur", GuetteurProperties.class)));
        application.run(args);
    }

    private static void prendreLaMain(GuetteurProperties reglages) {
        var secours = reglages.secours();
        if (!secours.actif()) {
            return;
        }
        if (reglages.redis().url().isBlank()) {
            throw new IllegalStateException("guetteur.secours.actif exige guetteur.redis.url");
        }
        var verrou = new Verrou(reglages.redis().url(), secours.cle(), secours.duree());
        verrouSecours = verrou;
        try {
            verrou.attendre();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("attente du verrou interrompue", e);
        }
        verrou.garder(() -> {
            LoggerFactory.getLogger(GuetteurApplication.class)
                    .error("Une autre instance a pris la main : arrêt immédiat, sans écrire les états");
            Runtime.getRuntime().halt(REDEMARRER);  // NOSONAR S1147 : arrêt voulu, le code 75 demande au superviseur de processus de relancer
        });
        // rendu après la fermeture du contexte, donc après la dernière sauvegarde des états
        SpringApplication.getShutdownHandlers().add(verrou::close);
    }
}
