package com.homelab.app.scheduler.run.executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.scheduler.ConnexionTester;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.message.ConnexionKafka;
import com.homelab.app.scheduler.message.FabriqueProducteur;
import com.homelab.app.scheduler.message.SondeKafka;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.UnknownVariableException;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Jobs MESSAGE : publie un message sur un topic Apache Kafka (connexion KAFKA de l'application du job).
 * Payload : {@code {"connexion":"nom","topic":"…","key":"…","value":"…","headers":{"k":"v"}}} ; {@code value} est
 * un texte, ou un objet/tableau JSON publié sérialisé. Le payload est rendu avec les variables du run
 * ({@code {{NOM}}}) AVANT son analyse, comme pour HTTP.
 *
 * <p>Succès = acquittement du broker ({@code acks=all}, idempotence) ; la sortie du run donne topic, partition et
 * offset, jamais le contenu. Sémantique « au moins une fois » : un retry du moteur après un acquittement perdu
 * publie le message une seconde fois.
 *
 * <p>Un secret ne part jamais dans le message : une variable secrète référencée par le payload, ou la valeur d'un
 * secret retrouvée dans le texte rendu (clé, valeur, en-têtes), fait échouer le run avant toute connexion
 * (le masquage de la sortie du run ne protège pas le message réellement envoyé).
 */
@Component
@ConditionalOnProperty(name = "scheduler.message.enabled", havingValue = "true")
public class MessageExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(MessageExecutor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Plafond de taille (octets UTF-8 de la clé, de la valeur et des en-têtes) : sous le 1 Mio par défaut du broker. */
    public static final int MAX_OCTETS = 1_000_000;
    private static final int MAX_EN_TETES = 50;
    /** Au-delà, les délais en millisecondes dépasseraient le type entier du client. */
    private static final int DELAI_MAX_SECONDES = 86_400;
    private static final int DELAI_REQUETE_MAX_MS = 30_000;
    private static final long TRANCHE_ATTENTE_MS = 100;
    private static final int TOPICS_AFFICHES = 10;
    private static final Duration DELAI_TEST = Duration.ofSeconds(10);

    private static final Pattern TOPIC = Pattern.compile("[A-Za-z0-9._-]{1,249}");
    private static final Pattern NOM_EN_TETE = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    private final ConnexionService connexions;
    private final SecretProvider secrets;
    private final VariableService variableService;
    private final FabriqueProducteur fabrique;
    private final SondeKafka sonde;
    private final ExecutorService workers;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    /** Message à publier, après rendu des variables et analyse du payload. */
    private record Message(String connexion, String topic, String cle, String valeur, Map<String, String> entetes) {
    }

    /** Annulation d'un run : drapeau (vérifié avant l'envoi et pendant l'attente) et producteur à fermer. */
    private static final class EtatRun {
        volatile boolean annule;
        volatile Producer<String, String> producteur;
        private final AtomicBoolean ferme = new AtomicBoolean();

        /** Ferme le producteur au plus une fois (un MockProducer refuse une seconde fermeture). */
        void fermer(Duration delai) {
            Producer<String, String> p = producteur;
            if (p != null && ferme.compareAndSet(false, true)) {
                try {
                    p.close(delai);
                } catch (RuntimeException e) {
                    LOG.warn("Fermeture du producteur Kafka impossible ({})", e.toString());
                }
            }
        }
    }

    private final SchedulerProperties properties;

    public MessageExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                           ConnexionService connexions, SecretProvider secrets, FabriqueProducteur fabrique,
                           SondeKafka sonde) {
        super(runState, variableService);
        this.properties = properties;
        this.variableService = variableService;
        this.connexions = connexions;
        this.secrets = secrets;
        this.fabrique = fabrique;
        this.sonde = sonde;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "message-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
    }

    @Override
    public JobType type() {
        return JobType.MESSAGE;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucun message publié", run.getId());
            return;
        }
        lancer(workers, run, () -> executer(run));
    }

    private void executer(Run run) {
        EtatRun etat = new EtatRun();
        if (run.getId() != null) {
            enCours.put(run.getId(), etat);
        }
        try {
            Map<String, String> variables = variables(run); // mémorise aussi les secrets pour le masquage
            Set<String> secretsDesVariables = variableService.secretValues(run);
            String refus = variableSecreteUtilisee(run, variables, secretsDesVariables);
            if (refus != null) {
                fail(run, null, refus);
                return;
            }
            String rendu;
            try {
                rendu = renderPayload(run);
            } catch (UnknownVariableException e) {
                fail(run, null, e.getMessage());
                return;
            }
            Message message = lireMessage(rendu);

            Connexion connexion = connexions.resoudre(run, message.connexion());
            if (connexion.getType() != ConnexionType.KAFKA) {
                fail(run, null, "La connexion « " + message.connexion() + " » n'est pas de type KAFKA");
                return;
            }
            connexions.verifierPourUsage(connexion); // options saines, secret propre à l'application, AVANT de le lire
            String secret = connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                    ? null : secrets.resolve(connexion.getSecretRef());
            Set<String> interdits = new HashSet<>(secretsDesVariables);
            if (secret != null) {
                Set<String> formes = ConnexionKafka.formesDuSecret(secret);
                ajouterSecrets(run, formes); // avant toute connexion : un message d'erreur du client peut le reprendre
                interdits.addAll(formes);
            }
            if (fuiteDeSecret(message, interdits)) {
                fail(run, null, "Le message contient la valeur d'un secret (variable ou connexion) : publication refusée");
                return;
            }

            int delai = delai(run);
            RecordMetadata resultat = publier(run, etat, connexion, secret, message, delai);
            succeed(run, 0, "kafka", "topic=" + resultat.topic() + " partition=" + resultat.partition()
                    + " offset=" + (resultat.hasOffset() ? String.valueOf(resultat.offset()) : "inconnu"));
        } catch (Exception e) {
            fail(run, null, etat.annule ? "Run annulé"
                    : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
    }

    /** Délai du job borné ; les délais du client sont posés à cette valeur. */
    private int delai(Run run) {
        Integer demande = run.getJob().getTimeoutSeconds();
        return Math.min(DELAI_MAX_SECONDES, Math.max(1, demande != null ? demande
                : properties.getMessage().getTimeoutDefautSecondes()));
    }

    /**
     * Refuse une variable secrète dans le message : le payload en référence une dont la valeur est secrète.
     * Contrôle fait avant le rendu, donc avant que la valeur ne soit manipulée.
     */
    private static String variableSecreteUtilisee(Run run, Map<String, String> variables, Set<String> secretes) {
        for (String nom : TemplateRenderer.nomsDeVariables(run.getJob().getTaskPayload())) {
            String valeur = variables.get(nom);
            if (valeur != null && secretes.contains(valeur)) {
                return "La variable secrète « " + nom + " » ne peut pas être publiée dans un message";
            }
        }
        return null;
    }

    /** Vrai si le topic, la clé, la valeur ou un en-tête contient un secret (forme brute ou échappée JSON). */
    private static boolean fuiteDeSecret(Message message, Set<String> secrets) {
        Set<String> formes = new HashSet<>();
        for (String s : secrets) {
            if (s != null && !s.isEmpty()) {
                formes.add(s);
                formes.add(TemplateRenderer.echapperJson(s));
            }
        }
        List<String> textes = new ArrayList<>();
        textes.add(message.topic());
        textes.add(message.cle());
        textes.add(message.valeur());
        message.entetes().forEach((nom, valeur) -> {
            textes.add(nom);
            textes.add(valeur);
        });
        for (String texte : textes) {
            if (texte == null) {
                continue;
            }
            for (String forme : formes) {
                if (texte.contains(forme)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Ouvre le producteur, envoie, attend l'acquittement et ferme le producteur dans tous les cas. */
    private RecordMetadata publier(Run run, EtatRun etat, Connexion connexion, String secret, Message message,
                                   int delai) throws Exception {
        long echeance = System.nanoTime() + TimeUnit.SECONDS.toNanos(delai);
        Map<String, Object> cfg = new LinkedHashMap<>(ConnexionKafka.configuration(connexion, secret));
        configurerProducteur(cfg, run, delai);
        boolean reussi = false;
        try {
            Producer<String, String> producteur = fabrique.creer(cfg);
            etat.producteur = producteur;
            if (etat.annule) {
                throw new IllegalStateException("Run annulé"); // rien n'est envoyé
            }
            List<Header> entetes = new ArrayList<>();
            message.entetes().forEach((nom, valeur) ->
                    entetes.add(new RecordHeader(nom, valeur.getBytes(StandardCharsets.UTF_8))));
            RecordMetadata resultat = attendre(
                    producteur.send(new ProducerRecord<>(message.topic(), null, message.cle(), message.valeur(), entetes)),
                    etat, echeance, delai);
            reussi = true;
            return resultat;
        } finally {
            // fermeture AVANT que le run ne passe en état terminal ; forcée sauf après un acquittement
            etat.fermer(reussi ? Duration.ofSeconds(5) : Duration.ZERO);
        }
    }

    /** Propriétés propres au producteur : acquittement complet, idempotence, tous les délais bornés par celui du job. */
    private static void configurerProducteur(Map<String, Object> cfg, Run run, int delai) {
        int delaiMs = delai * 1000;
        cfg.put("client.id", "app0000-run-" + run.getId());
        cfg.put("acks", "all");
        cfg.put("enable.idempotence", true);
        cfg.put("linger.ms", 0);
        cfg.put("max.block.ms", delaiMs);
        cfg.put("delivery.timeout.ms", delaiMs);
        cfg.put("request.timeout.ms", Math.min(DELAI_REQUETE_MAX_MS, delaiMs));
    }

    /**
     * Attend l'acquittement par tranches : le drapeau d'abort et l'échéance globale sont revus à chaque tranche,
     * donc pris en compte même si la fermeture du producteur ne fait pas échouer la promesse.
     */
    private static RecordMetadata attendre(Future<RecordMetadata> envoi, EtatRun etat, long echeance, int delai)
            throws Exception {
        while (true) {
            long restantMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0, echeance - System.nanoTime()));
            try {
                return envoi.get(Math.max(1, Math.min(TRANCHE_ATTENTE_MS, restantMs)), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // pas encore d'acquittement : on revoit les drapeaux ci-dessous
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw cause instanceof Exception exception ? exception : e;
            }
            if (etat.annule) {
                throw new IllegalStateException("Run annulé");
            }
            if (echeance - System.nanoTime() <= 0) {
                throw new IllegalStateException("Délai dépassé (" + delai + " s)");
            }
        }
    }

    /** Analyse le payload rendu. @throws IllegalArgumentException message prêt à être conservé */
    private static Message lireMessage(String rendu) {
        JsonNode spec;
        try {
            spec = MAPPER.readTree(rendu == null ? "" : rendu);
        } catch (Exception e) {
            spec = null;
        }
        if (spec == null || !spec.isObject()) {
            throw new IllegalArgumentException("Payload MESSAGE invalide : JSON attendu "
                    + "{\"connexion\",\"topic\",\"value\"}");
        }
        String connexion = texteObligatoire(spec, "connexion");
        String topic = texteObligatoire(spec, "topic");
        if (connexion.isBlank() || topic.isBlank() || !spec.hasNonNull("value")) {
            throw new IllegalArgumentException(
                    "Payload MESSAGE invalide : champs « connexion », « topic » et « value » obligatoires");
        }
        if (!TOPIC.matcher(topic).matches() || topic.equals(".") || topic.equals("..")) {
            throw new IllegalArgumentException(
                    "Topic invalide (attendu : [A-Za-z0-9._-]{1,249}, ni « . » ni « .. ») : " + topic);
        }
        String cle = null;
        if (spec.hasNonNull("key")) {
            if (!spec.get("key").isValueNode()) {
                throw new IllegalArgumentException("Payload MESSAGE invalide : « key » doit être un texte");
            }
            cle = spec.get("key").asText();
        }
        JsonNode v = spec.get("value");
        String valeur;
        try {
            valeur = v.isContainerNode() ? MAPPER.writeValueAsString(v) : v.asText();
        } catch (Exception e) {
            throw new IllegalArgumentException("Payload MESSAGE invalide : « value » non sérialisable");
        }
        Map<String, String> entetes = lireEnTetes(spec.get("headers"));
        long octets = octets(cle) + octets(valeur);
        for (Map.Entry<String, String> e : entetes.entrySet()) {
            octets += octets(e.getKey()) + octets(e.getValue());
        }
        if (octets > MAX_OCTETS) {
            throw new IllegalArgumentException("Le message dépasse la taille maximale (" + octets + " octets > "
                    + MAX_OCTETS + ")");
        }
        return new Message(connexion, topic, cle, valeur, entetes);
    }

    private static Map<String, String> lireEnTetes(JsonNode noeud) {
        Map<String, String> entetes = new LinkedHashMap<>();
        if (noeud == null || noeud.isNull()) {
            return entetes;
        }
        if (!noeud.isObject()) {
            throw new IllegalArgumentException("Payload MESSAGE invalide : « headers » doit être un objet");
        }
        if (noeud.size() > MAX_EN_TETES) {
            throw new IllegalArgumentException("Payload MESSAGE invalide : " + MAX_EN_TETES + " en-têtes au plus");
        }
        noeud.fields().forEachRemaining(e -> {
            if (!NOM_EN_TETE.matcher(e.getKey()).matches()) {
                throw new IllegalArgumentException(
                        "Payload MESSAGE invalide : nom d'en-tête invalide (attendu [A-Za-z0-9_.-]{1,128}) : "
                                + e.getKey());
            }
            if (!e.getValue().isValueNode() || e.getValue().isNull()) {
                throw new IllegalArgumentException(
                        "Payload MESSAGE invalide : la valeur de l'en-tête « " + e.getKey() + " » doit être un texte");
            }
            entetes.put(e.getKey(), e.getValue().asText());
        });
        return entetes;
    }

    private static String texteObligatoire(JsonNode spec, String champ) {
        JsonNode valeur = spec.path(champ);
        return valeur.isTextual() ? valeur.asText() : "";
    }

    private static long octets(String texte) {
        return texte == null ? 0 : texte.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Teste la connexion sans publier : joint le cluster avec la même configuration que le producteur, lit ses
     * métadonnées et liste ses topics. Le message ne contient jamais le secret.
     */
    public ConnexionTester.Resultat tester(Connexion connexion) {
        Set<String> lus = new HashSet<>();
        try {
            connexions.verifierPourUsage(connexion);
            String secret = connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                    ? null : secrets.resolve(connexion.getSecretRef());
            if (secret != null) {
                lus.addAll(ConnexionKafka.formesDuSecret(secret));
            }
            SondeKafka.Cluster cluster = sonde.sonder(ConnexionKafka.configuration(connexion, secret), DELAI_TEST);
            return new ConnexionTester.Resultat(true, "Cluster Kafka joignable : " + cluster.brokers()
                    + " broker(s), " + cluster.topics().size() + " topic(s)" + apercu(cluster.topics()));
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            Set<String> masquer = new HashSet<>(lus);
            lus.forEach(s -> masquer.add(TemplateRenderer.echapperJson(s)));
            return new ConnexionTester.Resultat(false, redact(message, masquer));
        }
    }

    private static String apercu(List<String> topics) {
        if (topics.isEmpty()) {
            return "";
        }
        String debut = String.join(", ", topics.subList(0, Math.min(TOPICS_AFFICHES, topics.size())));
        return " (" + debut + (topics.size() > TOPICS_AFFICHES ? ", …" : "") + ")";
    }

    /**
     * Annule le run : drapeau (rien n'est envoyé si l'abort précède l'envoi) puis fermeture forcée du producteur,
     * qui interrompt aussi un {@code send} bloqué sur les métadonnées. Limite : un message déjà accepté par le broker
     * reste publié.
     */
    @Override
    public boolean abort(Run run) {
        EtatRun etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annule = true;
        etat.fermer(Duration.ZERO);
        return true;
    }
}
