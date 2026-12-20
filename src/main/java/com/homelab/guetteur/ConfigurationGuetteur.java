package com.homelab.guetteur;

import com.homelab.guetteur.alerte.Dependances;
import com.homelab.guetteur.alerte.Fraicheur;
import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.alerte.Oscillations;
import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.export.ExportCsv;
import com.homelab.guetteur.export.JournalControles;
import com.homelab.guetteur.export.KafkaControles;
import com.homelab.guetteur.metriques.Activite;
import com.homelab.guetteur.metriques.Disponibilite;
import com.homelab.guetteur.metriques.MetriquesPrometheus;
import com.homelab.guetteur.metriques.ServeurMetriques;
import com.homelab.guetteur.repartition.DureesMesurees;
import com.homelab.guetteur.repartition.Repartiteur;
import com.homelab.guetteur.repartition.RegistreRedis;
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
import com.homelab.guetteur.livestatus.CommandesExternes;
import com.homelab.guetteur.suivi.Journal;
import com.homelab.guetteur.suivi.MagasinRedis;
import com.homelab.guetteur.suivi.Sauvegarde;
import com.homelab.guetteur.versionnee.Cheffe;
import com.homelab.guetteur.versionnee.Suiveur;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import com.homelab.guetteur.suivi.Suivi;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import com.homelab.guetteur.modele.Donnees;
import com.homelab.guetteur.mesures.Mesures;
import java.net.URI;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.ApplicationRunner;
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
    private static final String CLOSE = "close";


    /** La configuration complète (tous les hôtes, avant partage), remplacée à chaque rechargement. */
    private volatile com.homelab.guetteur.config.Configuration complete;

    /** Sans répertoire de configuration : les données de démonstration. */
    @Bean
    Donnees donnees(GuetteurProperties reglages, ObjectProvider<Repartiteur> repartiteur,
            ConfigurableApplicationContext contexte, ObjectProvider<Suiveur> suiveur) {
        Path repertoire = repertoire(reglages, suiveur);
        if (repertoire == null) {
            return new Donnees();
        }
        var chargee = ChargeurConfiguration.charger(repertoire);
        complete = chargee;
        int total = reglages.partage().total();
        if (reglages.partage().dynamique()) {
            return dynamique(reglages, repartiteur.getObject(), contexte);
        }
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

    /**
     * Où lire les {@code .cfg} : le répertoire local de l'ensemble actif quand la configuration versionnée est en service,
     * sinon {@code guetteur.configuration} ; {@code null} sans l'un ni l'autre (données de démonstration).
     */
    private static Path repertoire(GuetteurProperties reglages, ObjectProvider<Suiveur> suiveur) {
        Suiveur actif = suiveur == null ? null : suiveur.getIfAvailable();
        if (actif != null) {
            return actif.courant();
        }
        return reglages.configuration().isBlank() ? null : Path.of(reglages.configuration());
    }

    /**
     * Répartition dynamique : attend l'affectation du chef (qui peut compter jusqu'à la stabilisation de la présence),
     * garde les hôtes qu'elle donne à ce réplica, et demande un redémarrage quand une affectation suivante les change.
     */
    private Donnees dynamique(GuetteurProperties reglages, Repartiteur repartiteur, ConfigurableApplicationContext contexte) {
        var chargee = complete;
        int indice = indicePartage(reglages);
        var affectation = repartiteur.attendre();
        var restreinte = Partage.restreindre(chargee, hote -> affectation.proprietaire(hote) == indice);
        var donnees = new Donnees(restreinte);
        // à chaud : la configuration complète reste en mémoire, un changement d'affectation en tire les hôtes du moment.
        // Le redémarrage ne sert plus que de repli, si l'application échoue.
        repartiteur.suivre(affectation, chargee.hotes().stream().map(h -> h.hote()).collect(java.util.stream.Collectors.toSet()),
                hotes -> donnees.appliquer(Partage.restreindre(complete, hotes::contains)), () -> quitter(contexte));
        repartiteur.demarrer();
        LoggerFactory.getLogger(ConfigurationGuetteur.class).info(
                "Répartition dynamique : réplica {}, affectation {} sur les réplicas {}, {} hôtes sur {}, {} services sur {}",
                indice, affectation.generation(), affectation.membres(), restreinte.hotes().size(), chargee.hotes().size(),
                restreinte.services().size(), chargee.services().size());
        return donnees;
    }

    /** L'affectation n'est appliquée qu'une fois tout démarré : tout ce qui suit les hôtes doit déjà les suivre. */
    @Bean
    ApplicationRunner activerLaRepartition(ObjectProvider<Repartiteur> repartiteur) {
        return arguments -> repartiteur.ifAvailable(Repartiteur::activer);
    }

    /** Le chef de la répartition dynamique : un seul par cluster, le verrou passe à un autre s'il tombe. */
    @Bean(destroyMethod = CLOSE)
    @ConditionalOnExpression("'${guetteur.partage.mode:statique}' == 'dynamique'")
    Repartiteur repartiteur(GuetteurProperties reglages, ObjectProvider<Suiveur> suiveur) {
        var p = reglages.partage();
        if (reglages.redis().url().isBlank() || repertoire(reglages, suiveur) == null) {
            throw new IllegalStateException("guetteur.partage.mode=dynamique exige guetteur.redis.url et guetteur.configuration"
                    + " (ou guetteur.versionnee.racine)");
        }
        var registre = new RegistreRedis(reglages.redis().url(), reglages.redis().cle() + ":repartition", p.presence());
        var magasin = new MagasinRedis(reglages.redis().url(), reglages.redis().cle());
        return new Repartiteur(registre, indicePartage(reglages),
                new Repartiteur.Reglages(p.total(), p.battement(), p.stabilisation(), p.reevaluation(), p.seuil(),
                        p.tolerance(), p.transfert(), p.isolement()),
                () -> ChargeurConfiguration.charger(repertoire(reglages, suiveur)),
                () -> DureesMesurees.de(magasin.lire()), System::currentTimeMillis, pause -> {
                    try {
                        Thread.sleep(pause);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("attente de l'affectation interrompue", e);
                    }
                }).avecFermeture(magasin::close);
    }

    private static String cleRedis(GuetteurProperties reglages) {
        int total = reglages.partage().total();
        // répartition dynamique : un seul hash pour tous, l'état d'un hôte le suit d'un réplica à l'autre
        if (reglages.partage().dynamique() || total <= 1) {
            return reglages.redis().cle();
        }
        return Partage.cleRedis(reglages.redis().cle(), total, indicePartage(reglages));
    }

    /** L'indice de ce réplica ; {@code auto} lit l'ordinal du nom d'hôte (le pod d'un StatefulSet). */
    private static int indicePartage(GuetteurProperties reglages) {
        var partage = reglages.partage();
        String nom = System.getenv("HOSTNAME");  // NOSONAR S5304 : HOSTNAME donne l'ordinal du pod (guetteur-1), rien de secret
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
    @Bean(destroyMethod = CLOSE)
    @ConditionalOnExpression("!'${guetteur.redis.url:}'.isEmpty()")
    Sauvegarde sauvegarde(GuetteurProperties reglages, Donnees donnees) {
        var redis = reglages.redis();
        var sauvegarde = new Sauvegarde(new MagasinRedis(redis.url(), cleRedis(reglages)), donnees,
                reglages.partage().dynamique() ? indicePartage(reglages) : -1);
        repeter("sauvegarde", sauvegarde::ecrire, redis.sauvegarde());
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(List<Donnees.Surveille> objets) {
                sauvegarde.ajouter(objets);
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                sauvegarde.retirer(objets);
            }
        });
        return sauvegarde;
    }

    @Bean(destroyMethod = CLOSE)
    Base base(GuetteurProperties reglages, Donnees donnees) {
        var b = reglages.base();
        int total = reglages.partage().total();
        int indice = total <= 1 ? 0 : indicePartage(reglages);
        var base = b.url().isBlank() ? Base.memoire(java.util.UUID.randomUUID().toString(), indice, total)
                : new Base(b.url(), b.utilisateur(), b.motDePasse(), indice, total, b.connexionsMax());
        if (reglages.partage().dynamique()) {
            Runnable limiter = () -> base.limiterAuxHotes(donnees.surveilles().stream()
                    .filter(s -> s.definition().service() == null).map(s -> s.definition().hote()).toList());
            limiter.run();
            donnees.surChangement(new Donnees.Ecouteur() {
                @Override
                public void ajoutes(List<Donnees.Surveille> objets) {
                    limiter.run();
                }

                @Override
                public void retires(List<Donnees.Surveille> objets) {
                    limiter.run();
                }
            });
        }
        return base;
    }

    @Bean
    Journal journal(Base base, Donnees donnees, GuetteurProperties reglages) {
        var journal = new Journal(base, donnees, ConfigurationGuetteur::maintenant, reglages.suivi().journalLignesMax());
        var jour = new AtomicReference<>(LocalDate.now());
        repeter("journal", () -> {
            var aujourdhui = LocalDate.now();
            if (!aujourdhui.equals(jour.getAndSet(aujourdhui))) {
                journal.etatsCourants();
                journal.purger(reglages.conservationJours());
            }
        }, reglages.suivi().journal());
        return journal;
    }

    @Bean
    Suivi suivi(Base base, Donnees donnees, Journal journal, ObjectProvider<Sauvegarde> sauvegarde,
            GuetteurProperties reglages) {
        sauvegarde.getIfAvailable();
        var suivi = new Suivi(base, donnees, ConfigurationGuetteur::maintenant, journal);
        repeter("tic", suivi::tic, reglages.suivi().tic());
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(List<Donnees.Surveille> objets) {
                suivi.ajouter(objets);
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                suivi.retirer(objets);
            }
        });
        repeter("periodes", () -> donnees.actualiserPeriodes(LocalDateTime.now()), reglages.suivi().periodes());
        return suivi;
    }

    /** L'état des services dans un fichier CSV, réécrit à intervalle régulier (voir {@code guetteur.export.*}). */
    @Bean
    @ConditionalOnExpression("!'${guetteur.export.dossier:}'.isEmpty()")
    ExportCsv exportCsv(GuetteurProperties reglages, Donnees donnees) {
        int total = reglages.partage().total();
        String nom = total <= 1 ? "services.csv" : "services-" + indicePartage(reglages) + ".csv";
        var export = new ExportCsv(donnees, Path.of(reglages.export().dossier()).resolve(nom),
                ConfigurationGuetteur::maintenant).avecDroits(reglages.export().droits());
        repeter("export-csv", export::ecrire, (int) Math.max(1, reglages.export().intervalle().toSeconds()));
        return export;
    }

    /** Une ligne par contrôle (alarmes et contre-alarmes comprises), ajoutée à un fichier par jour. */
    @Bean
    @ConditionalOnExpression("!'${guetteur.export.dossier:}'.isEmpty()")
    JournalControles journalControles(GuetteurProperties reglages) {
        int total = reglages.partage().total();
        String prefixe = total <= 1 ? "controles" : "controles-" + indicePartage(reglages);
        var journal = new JournalControles(Path.of(reglages.export().dossier()), prefixe, ConfigurationGuetteur::maintenant)
                .avecDroits(reglages.export().droits());
        return reglages.export().journalFileMax() > 0 ? journal.avecFile(reglages.export().journalFileMax()) : journal;
    }

    /** Chaque contrôle publié sur Kafka (voir {@code guetteur.kafka.*}) ; un envoi lent ne ralentit pas les contrôles. */
    @Bean
    @ConditionalOnExpression("!'${guetteur.kafka.serveurs:}'.isEmpty()")
    KafkaControles kafkaControles(GuetteurProperties reglages) {
        int indice = reglages.partage().total() <= 1 ? 0 : indicePartage(reglages);
        var proprietes = new java.util.Properties();
        proprietes.put("bootstrap.servers", reglages.kafka().serveurs());
        proprietes.put("client.id", "guetteur-" + indice);
        proprietes.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        proprietes.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        var k = reglages.kafka();
        proprietes.put("acks", k.acks());
        proprietes.put("linger.ms", String.valueOf(k.linger().toMillis()));
        // Kafka absent : l'envoi attend au plus « attente-max » la connaissance du topic, dans son fil, jamais dans un contrôle
        proprietes.put("max.block.ms", String.valueOf(k.attenteMax().toMillis()));
        proprietes.put("request.timeout.ms", String.valueOf(k.delaiRequete().toMillis()));
        proprietes.put("delivery.timeout.ms", String.valueOf(k.delaiLivraison().toMillis()));
        return KafkaControles.avecFile(() -> new org.apache.kafka.clients.producer.KafkaProducer<>(proprietes),
                reglages.kafka().topic(), indice, ConfigurationGuetteur::maintenant,
                new KafkaControles.Reglages(k.fileMax(), k.reessai(), k.fermeture()));
    }

    /** Cumul de l'activité de l'ordonnanceur, pour les métriques. */
    @Bean
    Activite activite() {
        return new Activite();
    }

    /** État de chaque service pour Prometheus et Grafana (voir {@code guetteur.metriques.*}). */
    @Bean(destroyMethod = CLOSE)
    @ConditionalOnExpression("${guetteur.metriques.port:0} > 0")
    ServeurMetriques serveurMetriques(GuetteurProperties reglages, Donnees donnees,
            ObjectProvider<KafkaControles> kafka, Activite activite, ObjectProvider<Repartiteur> repartiteur,
            ObjectProvider<Cheffe> cheffe) {
        // GET /ready : la sonde de disponibilité du StatefulSet (voir Disponibilite)
        var m = reglages.metriques();
        var disponibilite = new Disponibilite(reglages.execution().active(), () -> donnees.surveilles().size(), activite,
                System::currentTimeMillis, m.resultatsAttendus(), m.fenetreEchec());
        var p = reglages.partage();
        var verrous = new java.util.LinkedHashMap<String, java.util.function.BooleanSupplier>();
        repartiteur.ifAvailable(r -> verrous.put("repartition", r::estChef));
        cheffe.ifAvailable(c -> verrous.put("configuration", c::detenu));
        if (GuetteurApplication.verrouSecours() != null) {
            verrous.put("secours", GuetteurApplication.verrouSecours()::detenu);
        }
        var metriques = new MetriquesPrometheus(donnees, kafka.getIfAvailable() == null ? null : kafka.getObject()::perdus,
                activite).avecPlafond(reglages.metriques().objetsAvecSeries(), reglages.metriques().fenetreRecente()).avecVerrous(verrous).avecPartage(p.mode(), p.total() <= 1 ? 0 : indicePartage(reglages), p.total());
        var serveur = new ServeurMetriques(metriques, disponibilite);
        serveur.demarrer(new java.net.InetSocketAddress(reglages.metriques().adresse(), reglages.metriques().port()));
        return serveur;
    }

    @Bean
    Executant executant(GuetteurProperties reglages) {
        var e = reglages.execution();
        return new Executant(e.repertoiresPlugins(), e.delai(), e.nrpeInterne()).avecReglages(e.sortieMax(), e.setsid());
    }

    @Bean
    Notificateur notificateur(Base base, Donnees donnees, Journal journal, Suivi suivi, Executant executant,
            GuetteurProperties reglages) {
        var notificateur = new Notificateur(base, donnees, journal, executant, ConfigurationGuetteur::maintenant,
                LocalDateTime::now);
        var n = reglages.notification();
        notificateur.avecReglages(n.abandon(), n.attenteMax(), n.lot());
        suivi.surArret((cible, type) -> notificateur.annoncer(cible, type, "", ""));
        repeter("envoi", notificateur::envoyer, n.envoi());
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
            Dependances dependances, GuetteurProperties reglages, ObjectProvider<JournalControles> journalControles,
            ObjectProvider<KafkaControles> kafkaControles, Activite activite) {
        var oscillations = new Oscillations(donnees, (cible, type) -> {
            journal.oscillation(cible, "FLAPPINGSTART".equals(type));
            notificateur.annoncer(cible, type, "", "");
        });
        // dans cet ordre : le journal d'abord ; le suivi lève les acquittements et l'oscillation est connue
        // avant la notification
        var observateurs = new ArrayList<Traitement.Observateur>(List.of(journal, suivi, oscillations, notificateur));
        journalControles.ifAvailable(observateurs::add);
        observateurs.add(activite);
        kafkaControles.ifAvailable(observateurs::add);
        if (!reglages.mesures().url().isBlank()) {
            var m = reglages.mesures();
            var mesures = new Mesures(URI.create(m.url()),
                    new Mesures.Reglages(m.fileMax(), m.lot(), m.delaiConnexion(), m.delai()));
            mesures.lier(donnees, reglages.mesures().graphe());
            donnees.surChangement(new Donnees.Ecouteur() {
                @Override
                public void ajoutes(List<Donnees.Surveille> objets) {
                    mesures.lier(donnees, reglages.mesures().graphe());
                }
            });
            repeter("mesures", mesures::envoyer, m.intervalle());
            observateurs.add(mesures);
        }
        var traitement = new Traitement(ConfigurationGuetteur::maintenant, observateurs);
        traitement.injoignableSi(dependances::injoignable);
        traitement.surEchecSuite(activite::echecSuite);
        return traitement;
    }

    @Bean
    CommandesExternes commandesExternes(Donnees donnees, Suivi suivi, Journal journal, Traitement traitement,
            Notificateur notificateur, ObjectProvider<Ordonnanceur> ordonnanceur, GuetteurProperties reglages,
            ObjectProvider<Repartiteur> repartiteur, ConfigurableApplicationContext contexte,
            ObjectProvider<Suiveur> suiveur) {
        var commandes = new CommandesExternes(donnees, suivi, journal, traitement,
                (cible, quand, force) -> ordonnanceur.ifAvailable(o -> o.relancer(cible, quand, force)));
        commandes.avecNotifications(notificateur);
        commandes.surRedemarrage(() -> recharger(repertoire(reglages, suiveur), reglages, donnees,
                repartiteur.getIfAvailable(), contexte));
        // un nouvel ensemble actif (activation, retour arrière) s'applique comme un RESTART_PROGRAM, sur son répertoire
        suiveur.ifAvailable(s -> s.surChangement(chemin -> recharger(chemin, reglages, donnees,
                repartiteur.getIfAvailable(), contexte)));
        return commandes;
    }

    /**
     * RESTART_PROGRAM : relit les fichiers et les applique à chaud, sans redémarrer. Une configuration refusée laisse
     * tourner l'ancienne ; si l'application échoue en route, le processus redémarre (code 75) pour repartir proprement.
     */
    private synchronized void recharger(Path repertoire, GuetteurProperties reglages, Donnees donnees,
            Repartiteur repartiteur, ConfigurableApplicationContext contexte) {
        var journal = LoggerFactory.getLogger(ConfigurationGuetteur.class);
        if (repertoire == null) {
            return;
        }
        var raison = new ByteArrayOutputStream();
        if (Verification.executer(repertoire, new PrintStream(raison, true, StandardCharsets.UTF_8),
                reglages.partage().total(), reglages.partage().dynamique()) != 0) {
            journal.error("Rechargement refusé. {}", raison.toString(StandardCharsets.UTF_8).strip());
            return;
        }
        try {
            var nouvelle = ChargeurConfiguration.charger(repertoire);
            complete = nouvelle;
            int total = reglages.partage().total();
            if (repartiteur != null) {
                repartiteur.recharger(nouvelle.hotes().stream().map(h -> h.hote()).collect(java.util.stream.Collectors.toSet()));
            } else if (total > 1) {
                donnees.appliquer(Partage.restreindre(nouvelle, indicePartage(reglages), total));
            } else {
                donnees.appliquer(nouvelle);
            }
            journal.info("Configuration rechargée à chaud : {} hôtes, {} services", nouvelle.hotes().size(),
                    nouvelle.services().size());
        } catch (RuntimeException e) {
            journal.error("Rechargement à chaud en échec, redémarrage", e);
            quitter(contexte);
        }
    }

    /** Arrêt avec le code de redémarrage ; le lanceur (ou le kubelet) relance le processus. */
    private static void quitter(ConfigurableApplicationContext contexte) {
        // hors du fil de la connexion Livestatus, que l'arrêt va fermer
        // non daemon, quel que soit le fil appelant (celui du répartiteur l'est, et un fil hérite de son parent) : sinon la
        // JVM s'arrête avec le code 0 dès que le contexte a fermé les derniers fils, avant l'appel à System.exit
        Thread.ofPlatform().name("redemarrage").daemon(false)
                .start(() -> System.exit(SpringApplication.exit(contexte, () -> GuetteurApplication.REDEMARRER)));
    }

    private static long maintenant() {
        return Instant.now().getEpochSecond();
    }

    private static void repeter(String nom, Runnable tache, int secondes) {
        repeter(nom, tache, Duration.ofSeconds(secondes));
    }

    private static void repeter(String nom, Runnable tache, Duration periode) {
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(nom).factory())
                .scheduleAtFixedRate(() -> {
                    try {
                        tache.run();
                    } catch (RuntimeException ex) {
                        // une exception arrêterait la répétition sans bruit
                        LoggerFactory.getLogger(ConfigurationGuetteur.class).error("Tâche {} en échec", nom, ex);
                    }
                }, periode.toMillis(), periode.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Bean(destroyMethod = CLOSE)
    @ConditionalOnExpression("${guetteur.workers.port:0} > 0")
    ServeurWorkers serveurWorkers(GuetteurProperties reglages) throws IOException {
        var w = reglages.workers();
        if (w.jetons().isBlank()) {
            throw new IllegalStateException("guetteur.workers.port exige guetteur.workers.jetons");
        }
        return new ServeurWorkers(new InetSocketAddress(w.adresse(), w.port()),
                w.magasin().isBlank() ? null : Tls.serveur(Path.of(w.magasin()), w.motDePasse()),
                Jeton.lire(Path.of(w.jetons())), reglages.execution().delai(),
                new ServeurWorkers.Bornes(w.silenceMax(), w.presentation(), w.placesMax(), w.marge(),
                        w.presentationsSimultanees()));
    }

    @Bean(initMethod = "demarrer", destroyMethod = CLOSE)
    @ConditionalOnBooleanProperty("guetteur.execution.active")
    Ordonnanceur ordonnanceur(GuetteurProperties reglages, Donnees donnees, Traitement traitement,
            Executant executant, Dependances dependances, ObjectProvider<ServeurWorkers> serveurWorkers,
            Activite activite) {
        var ordonnanceur = new Ordonnanceur(donnees, executant, traitement, reglages.execution().paralleles(),
                reglages.execution().parallelesReseau(), reglages.execution().retoursParalleles());
        ordonnanceur.suspendreSi(dependances::bloqueControle);
        // enregistré en dernier : à un retrait, il arrête les contrôles avant que les états ne soient écrits
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(List<Donnees.Surveille> objets) {
                ordonnanceur.ajouter(objets);
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                ordonnanceur.retirer(objets);
            }
        });
        serveurWorkers.ifAvailable(serveur -> {
            ordonnanceur.deporter(serveur);
            // première vérification après 15 s : le temps pour les workers de se connecter
            repeter("zones", new SurveillanceZones(donnees, serveur::workers, traitement,
                    reglages.workers().temoin(), ConfigurationGuetteur::maintenant)::verifier,
                    reglages.workers().surveillance());
        });
        var fraicheur = new Fraicheur(donnees, ordonnanceur, ConfigurationGuetteur::maintenant);
        repeter("fraicheur", fraicheur::verifier, reglages.execution().fraicheur());
        var journal = LoggerFactory.getLogger(Ordonnanceur.class);
        repeter("bilan", () -> {
            var bilan = ordonnanceur.bilan();
            journal.info("{} s : {}", reglages.execution().bilan().toSeconds(), bilan);
            activite.ajouter(bilan);
        }, reglages.execution().bilan());
        return ordonnanceur;
    }
}
