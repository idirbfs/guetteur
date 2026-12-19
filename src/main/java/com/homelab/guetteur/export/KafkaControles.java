package com.homelab.guetteur.export;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publie chaque résultat de contrôle sur un topic Kafka, en JSON, avec les mêmes champs et le même classement
 * ({@code ALARME}, {@code CONTRE_ALARME}, {@code CONTROLE}) que {@link JournalControles}, plus le {@code replica} émetteur.
 * La clé est {@code hote/service} : tous les événements d'un service vont dans la même partition, dans l'ordre.
 *
 * <p>L'envoi ne ralentit jamais les contrôles : le message est mis dans une file bornée et un seul fil l'envoie. Si Kafka
 * est absent ou la file pleine, le message est perdu et compté ({@link #perdus()}) ; le journal CSV reste la référence.
 */
public class KafkaControles implements Traitement.Observateur, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaControles.class);

    /**
     * Bornes : messages gardés avant d'en perdre, délai avant de réessayer de créer un producteur qui n'a pas pu l'être
     * (adresse du broker introuvable, par exemple), et attente de l'envoi des derniers messages à la fermeture.
     */
    public record Reglages(int fileMax, Duration reessai, Duration fermeture) {
        public static final Reglages DEFAUT = new Reglages(10_000, Duration.ofSeconds(30), Duration.ofSeconds(5));
    }

    private Reglages reglages = Reglages.DEFAUT;

    private final Supplier<Producer<String, String>> fabrique;
    private final LongSupplier millis;
    private Producer<String, String> producteur;
    private long prochainEssai;
    private final String topic;
    private final int replica;
    private final LongSupplier horloge;
    private final Executor envoi;
    private final ExecutorService proprietaire;
    private final AtomicLong perdus = new AtomicLong();

    /** @param horloge secondes epoch UTC ; {@code envoi} : exécute l'envoi (un seul fil, pour garder l'ordre) */
    public KafkaControles(Producer<String, String> producteur, String topic, int replica, LongSupplier horloge,
            Executor envoi) {
        this(() -> producteur, topic, replica, horloge, envoi, System::currentTimeMillis, null);
        this.producteur = producteur;
    }

    /**
     * Le producteur est créé par {@code fabrique} au premier envoi, dans le fil d'envoi : une adresse de broker introuvable ne
     * doit jamais empêcher Guetteur de démarrer. Un échec compte le message comme perdu et la création est retentée après
     * 30 s. @param millis horloge de ces délais, en millisecondes
     */
    public KafkaControles(Supplier<Producer<String, String>> fabrique, String topic, int replica, LongSupplier horloge,
            Executor envoi, LongSupplier millis) {
        this(fabrique, topic, replica, horloge, envoi, millis, null);
    }

    /** Un fil dédié et une file de {@code reglages.fileMax()} messages. */
    public static KafkaControles avecFile(Supplier<Producer<String, String>> fabrique, String topic, int replica,
            LongSupplier horloge, Reglages reglages) {
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(reglages.fileMax()),
                tache -> {
                    var fil = new Thread(tache, "kafka-controles");
                    fil.setDaemon(true);
                    // Kafka charge ses classes par le chargeur du fil : celui du premier appelant (un fil virtuel ou du pool commun) est le chargeur
                    // système, qui ne voit pas les jars imbriqués de Guetteur (« DefaultJwtRetriever could not be found »)
                    fil.setContextClassLoader(KafkaControles.class.getClassLoader());
                    return fil;
                });
        var kafka = new KafkaControles(fabrique, topic, replica, horloge, pool, System::currentTimeMillis, pool);
        kafka.reglages = reglages;
        return kafka;
    }

    private KafkaControles(Supplier<Producer<String, String>> fabrique, String topic, int replica, LongSupplier horloge,
            Executor envoi, LongSupplier millis, ExecutorService proprietaire) {
        this.fabrique = fabrique;
        this.millis = millis;
        this.topic = topic;
        this.replica = replica;
        this.horloge = horloge;
        this.envoi = envoi;
        this.proprietaire = proprietaire;
    }

    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition t) {
        var l = cible.ligne();
        boolean hote = cible.definition().service() == null;
        String service = hote ? "" : cible.definition().service();
        var message = new LinkedHashMap<String, Object>();
        message.put("horodatage", Instant.ofEpochSecond(horloge.getAsLong()).toString());
        message.put("hote", cible.definition().hote());
        message.put("service", service);
        message.put("etat", JournalControles.nomEtat(hote, t.etat()));
        message.put("type_etat", t.type() == 1 ? "HARD" : "SOFT");
        message.put("tentative", t.essai() + "/" + (l.get("max_check_attempts") instanceof Number n ? n.intValue() : 0));
        message.put("evenement", JournalControles.evenement(t));
        message.put("sortie", String.valueOf(t.sortie()));
        message.put("mesures", l.get("perf_data") == null ? "" : l.get("perf_data").toString());
        message.put("duree_controle_s", l.get("execution_time") instanceof Number n ? n.doubleValue() : 0.0);
        message.put("replica", replica);
        var enregistrement = new ProducerRecord<>(topic, cible.definition().hote() + "/" + service,
                JsonMapper.shared().writeValueAsString(message));
        try {
            envoi.execute(() -> envoyer(enregistrement));
        } catch (RejectedExecutionException e) {
            perdu(e);
        }
    }

    private void envoyer(ProducerRecord<String, String> enregistrement) {
        try {
            var courant = producteur();
            if (courant == null) {
                perdu(new IllegalStateException("producteur Kafka indisponible"));
                return;
            }
            courant.send(enregistrement, (metadonnees, erreur) -> {
                if (erreur != null) {
                    perdu(erreur);
                }
            });
        } catch (RuntimeException | LinkageError e) {
            // LinkageError : une classe de Kafka introuvable ne doit pas tuer le fil d'envoi (un Error n'est pas une RuntimeException)
            perdu(e);
        }
    }

    /** Appelé par le seul fil d'envoi (ou, en essai, par l'appelant) : crée le producteur au besoin. */
    private synchronized Producer<String, String> producteur() {
        if (producteur == null && millis.getAsLong() >= prochainEssai) {
            try {
                producteur = fabrique.get();
            } catch (RuntimeException | LinkageError e) {
                prochainEssai = millis.getAsLong() + reglages.reessai().toMillis();
                LOG.error("Kafka : producteur impossible à créer, nouvel essai dans {} s : {}", reglages.reessai().toSeconds(),
                        e.toString());
            }
        }
        return producteur;
    }

    private void perdu(Throwable cause) {
        long n = perdus.incrementAndGet();
        if (n == 1 || n % 1000 == 0) {
            LOG.warn("Kafka : {} message(s) de contrôle perdu(s), dernier : {}", n, cause.toString());
        }
    }

    public long perdus() {
        return perdus.get();
    }

    @Override
    public void close() {
        if (proprietaire != null) {
            proprietaire.shutdown();
            try {
                proprietaire.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            if (producteur != null) {
                producteur.close(reglages.fermeture());
            }
        }
    }
}
