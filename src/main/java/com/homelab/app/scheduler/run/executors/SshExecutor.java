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
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Jobs SSH : exécute une commande sur une machine distante (connexion SSH de l'application du job).
 * Payload : {@code {"connexion":"nom","command":"…"}}. L'empreinte de la clé d'hôte ({@code hostKeySha256})
 * est obligatoire. Les variables passent par l'ENTRÉE STANDARD de {@code sh -s} ({@code export NOM='…'}),
 * jamais par la ligne de commande : elles n'apparaissent pas dans la liste des processus distants.
 */
@Component
@ConditionalOnProperty(name = "scheduler.ssh.enabled", havingValue = "true")
public class SshExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SshExecutor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Taille maximale de sortie conservée par run (caractères). */
    private static final int MAX_OUTPUT = 24_000;

    private final ConnexionService connexions;
    private final SecretProvider secrets;
    private final ExecutorService workers;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    /** Annulation d'un run : drapeau (vérifié avant l'envoi de la commande) et session ouverte. */
    private static final class EtatRun {
        volatile boolean annule;
        volatile ClientSession session;
    }

    public SshExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                       ConnexionService connexions, SecretProvider secrets) {
        super(runState, variableService);
        this.connexions = connexions;
        this.secrets = secrets;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "ssh-executor");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public JobType type() {
        return JobType.SSH;
    }

    /** Entoure de apostrophes ; une apostrophe devient {@code '\''} : la valeur reste littérale pour le shell. */
    public static String citer(String valeur) {
        return "'" + valeur.replace("'", "'\\''") + "'";
    }

    /** Empreinte d'une clé publique au format de {@code ssh-keygen -l} : {@code SHA256:<base64>}. */
    public static String empreinte(PublicKey cle) {
        return KeyUtils.getFingerPrint(cle);
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucune commande SSH lancée", run.getId());
            return;
        }
        workers.submit(() -> executer(run));
    }

    private void executer(Run run) {
        EtatRun etat = new EtatRun();
        if (run.getId() != null) {
            enCours.put(run.getId(), etat);
        }
        try {
            JsonNode spec = lirePayload(run.getJob().getTaskPayload());
            String nom = spec.path("connexion").asText("");
            String commande = spec.path("command").asText("");
            if (nom.isBlank() || commande.isBlank()) {
                fail(run, null, "Payload SSH invalide : champs « connexion » et « command » obligatoires");
                return;
            }
            Map<String, String> variables = variables(run);
            Connexion connexion = connexions.resoudre(run.getJob().getApplication().getId(), nom);
            if (connexion.getType() != ConnexionType.SSH) {
                fail(run, null, "La connexion « " + nom + " » n'est pas de type SSH");
                return;
            }
            connexions.verifierPourUsage(connexion); // options saines, secret propre à l'application, AVANT de le lire
            JsonNode options = MAPPER.readTree(connexion.getOptions());
            String attendue = options.path("hostKeySha256").asText("");
            boolean parCle = "KEY".equalsIgnoreCase(options.path("auth").asText("PASSWORD"));
            String secret = connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                    ? null : secrets.resolve(connexion.getSecretRef());
            if (secret != null) {
                ajouterSecrets(run, Set.of(secret)); // avant toute connexion
            }
            int delai = Math.max(1, run.getJob().getTimeoutSeconds() != null ? run.getJob().getTimeoutSeconds() : 3600);
            lancerCommande(run, etat, connexion, attendue, parCle, secret, script(variables, commande), delai);
        } catch (Exception e) {
            fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
    }

    private void lancerCommande(Run run, EtatRun etat, Connexion connexion, String attendue, boolean parCle,
                                String secret, String script, int delai) throws Exception {
        AtomicBoolean empreinteRefusee = new AtomicBoolean();
        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier((session, adresse, cleHote) -> {
            boolean ok = attendue.equals(empreinte(cleHote));
            if (!ok) {
                empreinteRefusee.set(true);
            }
            return ok;
        });
        client.start();
        try (ClientSession session = connecter(client, connexion, parCle, secret, delai)) {
            etat.session = session;
            if (etat.annule) {
                throw new IllegalStateException("Run annulé"); // la commande n'est jamais envoyée
            }
            int capacite = MAX_OUTPUT + margeSecrets(run);
            TamponBorne sortie = new TamponBorne(capacite);
            try (ChannelExec canal = session.createExecChannel("sh -s")) {
                canal.setOut(sortie);
                canal.setErr(sortie);
                canal.setIn(new ByteArrayInputStream(script.getBytes(StandardCharsets.UTF_8)));
                if (etat.annule) {
                    throw new IllegalStateException("Run annulé");
                }
                canal.open().verify(delai, TimeUnit.SECONDS);
                Set<ClientChannelEvent> evenements =
                        canal.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TimeUnit.SECONDS.toMillis(delai));
                if (evenements.contains(ClientChannelEvent.TIMEOUT)) {
                    canal.close(true);
                    fail(run, 124, "Délai dépassé (" + delai + " s)");
                    return;
                }
                Integer code = canal.getExitStatus();
                String texte = sortie.texte();
                if (code != null && code == 0) {
                    succeed(run, 0, "ssh", texte, MAX_OUTPUT, sortie.deborde());
                } else {
                    fail(run, code, texte.isEmpty() ? "code de sortie " + code : texte, MAX_OUTPUT, sortie.deborde());
                }
            }
        } catch (Exception e) {
            // la clé d'hôte est contrôlée pendant l'échange de clés : l'échec peut surgir à la connexion
            // comme à l'authentification ; la commande n'est dans tous les cas jamais envoyée
            if (empreinteRefusee.get()) {
                throw new IllegalStateException("Empreinte de clé d'hôte inattendue pour " + connexion.getHost());
            }
            throw e;
        } finally {
            client.stop();
        }
    }

    /** Connexion puis authentification (mot de passe ou clé privée PEM) ; l'appelant ferme la session. */
    private static ClientSession connecter(SshClient client, Connexion connexion, boolean parCle, String secret,
                                           int delai) throws Exception {
        int port = connexion.getPort() != null ? connexion.getPort() : 22;
        ClientSession session = client.connect(connexion.getUsername(), connexion.getHost(), port)
                .verify(delai, TimeUnit.SECONDS).getSession();
        try {
            if (parCle) {
                for (KeyPair paire : SecurityUtils.loadKeyPairIdentities(session, NamedResource.ofName("cle"),
                        new ByteArrayInputStream((secret == null ? "" : secret).getBytes(StandardCharsets.UTF_8)), null)) {
                    session.addPublicKeyIdentity(paire);
                }
            } else if (secret != null) {
                session.addPasswordIdentity(secret);
            }
            session.auth().verify(delai, TimeUnit.SECONDS);
            return session;
        } catch (Exception e) {
            session.close(true);
            throw e;
        }
    }

    /** Se connecte et s'authentifie sans exécuter de commande ; le message ne contient jamais le secret. */
    public ConnexionTester.Resultat tester(Connexion connexion) {
        String secret = null;
        AtomicBoolean empreinteRefusee = new AtomicBoolean();
        SshClient client = null;
        try {
            connexions.verifierPourUsage(connexion);
            JsonNode options = MAPPER.readTree(connexion.getOptions());
            String attendue = options.path("hostKeySha256").asText("");
            boolean parCle = "KEY".equalsIgnoreCase(options.path("auth").asText("PASSWORD"));
            secret = connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                    ? null : secrets.resolve(connexion.getSecretRef());
            client = SshClient.setUpDefaultClient();
            client.setServerKeyVerifier((session, adresse, cleHote) -> {
                boolean ok = attendue.equals(empreinte(cleHote));
                if (!ok) {
                    empreinteRefusee.set(true);
                }
                return ok;
            });
            client.start();
            try (ClientSession session = connecter(client, connexion, parCle, secret, 10)) {
                return new ConnexionTester.Resultat(true, "Connexion SSH établie");
            }
        } catch (Exception e) {
            String message = empreinteRefusee.get()
                    ? "Empreinte de clé d'hôte inattendue pour " + connexion.getHost()
                    : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new ConnexionTester.Resultat(false, redact(message, secret == null ? Set.of() : Set.of(secret)));
        } finally {
            if (client != null) {
                client.stop();
            }
        }
    }

    /** Variables exportées (noms valides seulement, valeurs citées) puis la commande. */
    private static String script(Map<String, String> variables, String commande) {
        StringBuilder s = new StringBuilder();
        variables.forEach((nom, valeur) -> {
            if (VariableService.NAME_PATTERN.matcher(nom).matches() && valeur != null) {
                s.append("export ").append(nom).append('=').append(citer(valeur)).append('\n');
            }
        });
        return s.append(commande).append('\n').toString();
    }

    private static JsonNode lirePayload(String payload) {
        try {
            JsonNode spec = MAPPER.readTree(payload == null ? "" : payload);
            if (spec != null && spec.isObject()) {
                return spec;
            }
        } catch (Exception e) {
            // traité ci-dessous
        }
        throw new IllegalArgumentException("Payload SSH invalide : JSON attendu {\"connexion\",\"command\"}");
    }

    /**
     * Annule le run : drapeau (la commande n'est pas envoyée si l'abort précède l'ouverture du canal) puis
     * fermeture de la session. Limite : une commande déjà démarrée sur la machine distante n'est PAS tuée
     * (pas de PTY ni de signal) ; seule la liaison est coupée.
     */
    @Override
    public boolean abort(Run run) {
        EtatRun etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annule = true;
        ClientSession session = etat.session;
        if (session != null) {
            session.close(true);
        }
        return true;
    }

    /** Tampon de sortie borné (sortie standard et erreur mélangées) ; {@code deborde} si du texte est jeté. */
    private static final class TamponBorne extends OutputStream {
        private final ByteArrayOutputStream octets = new ByteArrayOutputStream();
        private final int capacite;
        private boolean deborde;

        TamponBorne(int capacite) {
            this.capacite = capacite;
        }

        @Override
        public synchronized void write(int b) {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            int place = capacite - octets.size();
            if (place > 0) {
                octets.write(b, off, Math.min(len, place));
            }
            if (len > place) {
                deborde = true;
            }
        }

        synchronized String texte() {
            return octets.toString(StandardCharsets.UTF_8);
        }

        synchronized boolean deborde() {
            return deborde;
        }
    }
}
