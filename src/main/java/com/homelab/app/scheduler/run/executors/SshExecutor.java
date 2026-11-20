package com.homelab.app.scheduler.run.executors;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.ConnexionTester;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.ssh.AccesSsh;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    private static final int MAX_OUTPUT = ExecutorSupport.SORTIE_MAX;

    private final AccesSsh acces;
    private final ExecutorService workers;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    /** Annulation d'un run : drapeau (vérifié avant l'envoi de la commande) et session ouverte. */
    private static final class EtatRun {
        volatile boolean annule;
        volatile ClientSession session;
    }

    private final SchedulerProperties properties;

    public SshExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                       AccesSsh acces) {
        super(runState, variableService);
        this.properties = properties;
        this.acces = acces;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "ssh-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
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
        lancer(workers, run, () -> executer(run));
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
            // connexion de l'application du job, options saines, secret propre à l'application AVANT de le lire
            AccesSsh.Cible cible = acces.preparer(run, nom);
            if (cible.secret() != null) {
                ajouterSecrets(run, Set.of(cible.secret())); // avant toute connexion
            }
            int delai = properties.timeoutDe(run.getJob().getTimeoutSeconds());
            lancerCommande(run, etat, cible, script(variables, commande), delai);
        } catch (Exception e) {
            fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
    }

    private void lancerCommande(Run run, EtatRun etat, AccesSsh.Cible cible, String script, int delai)
            throws Exception {
        // la session est annoncée dès qu'elle existe (avant l'authentification) : un abort la ferme aussitôt ;
        // empreinte inattendue et authentification refusée sortent en AccesSsh.RefusPermanent, commande jamais envoyée
        try (AccesSsh.Ouverte ouverte = AccesSsh.ouvrir(cible, delai, s -> etat.session = s)) {
            ClientSession session = ouverte.session();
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
        }
    }

    /** Se connecte et s'authentifie sans exécuter de commande ; le message ne contient jamais le secret. */
    public ConnexionTester.Resultat tester(Connexion connexion) {
        String secret = null;
        try {
            AccesSsh.Cible cible = acces.preparer(connexion);
            secret = cible.secret();
            try (AccesSsh.Ouverte ouverte = AccesSsh.ouvrir(cible, 10, s -> { })) {
                return new ConnexionTester.Resultat(true, "Connexion SSH établie");
            }
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new ConnexionTester.Resultat(false, redact(message, secret == null ? Set.of() : Set.of(secret)));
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
        throw new RequeteInvalide("Payload SSH invalide : JSON attendu {\"connexion\",\"command\"}");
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
