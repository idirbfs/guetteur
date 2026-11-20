package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.sorties.SortiesShell;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exécution locale : le payload du job est passé à /bin/sh -c <payload>. */
@Component
public class ShellExecutor extends ExecutorSupport implements RunExecutor {

    public static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ShellExecutor.class);

    /** Taille maximale de sortie conservée par run (caractères) : valeur commune à tous les exécuteurs. */
    private static final int MAX_OUTPUT = ExecutorSupport.SORTIE_MAX;

    // Registre des process vivants pour abort réel (run id -> process)
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();

    private final ExecutorService workers;
    private final SchedulerProperties properties;

    public ShellExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService) {
        super(runState, variableService);
        this.properties = properties;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "shell-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
    }

    @Override
    public JobType type() {
        return JobType.SHELL;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucun shell lancé", run.getId());
            return;
        }
        String payload = run.getJob().getTaskPayload();
        int timeoutSeconds = properties.timeoutDe(run.getJob().getTimeoutSeconds());

        lancer(workers, run, () -> {
            java.nio.file.Path repertoire = null;
            java.nio.file.Path fichierSorties = null;
            try {
                // Variables passées en ENVIRONNEMENT, jamais substituées dans le texte de la commande
                // (risque d'injection) : $NOM / ${NOM} sont développés par le shell lui-même.
                Map<String, String> vars = variables(run);
                ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", payload == null ? "" : payload);
                repertoire = ShellEnvironnement.creerRepertoire(properties.getShell().getWorkDir(), run.getId());
                pb.directory(repertoire.toFile());
                // environnement maîtrisé : rien n'est hérité du pod hors liste blanche (DB_PASSWORD, Secrets injectés…)
                pb.environment().clear();
                pb.environment().putAll(ShellEnvironnement.construire(System.getenv(),
                        properties.getShell().getVariablesHeritees(), repertoire, vars));
                // fichier dédié aux sorties (NOM=valeur par ligne) : pas de limite de tampon stdout ; supprimé en fin de run
                fichierSorties = java.nio.file.Files.createTempFile("app0000-sorties-", ".txt");
                pb.environment().put(SortiesShell.VARIABLE_FICHIER, fichierSorties.toString());
                pb.redirectErrorStream(true);
                Process process = pb.start();
                if (run.getId() != null) {
                    processes.put(run.getId(), process);
                } else {
                    LOG.warn("Run sans identifiant, abort impossible pour {} ", run.getJob().getName());
                }

                // La sortie est lue dans un thread dédié : la lecture bloquante ne doit jamais
                // empêcher l'application du timeout (script silencieux type « sleep »).
                // marge au-delà de MAX_OUTPUT : un secret à cheval sur la limite est lu en entier,
                // masqué, puis la troncature à MAX_OUTPUT a lieu (dans succeed / fail)
                int capacite = MAX_OUTPUT + margeSecrets(run);
                StringBuilder output = new StringBuilder();
                AtomicBoolean deborde = new AtomicBoolean();
                Thread outputReader = new Thread(() -> drain(process, output, capacite, deborde), "shell-output");
                outputReader.setDaemon(true);
                outputReader.start();

                boolean finished = process.waitFor(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
                if (!finished) {
                    killTree(process);
                    outputReader.join(2_000);
                    fail(run, 124, "Timeout d'exécution (" + Duration.ofSeconds(timeoutSeconds) + ")");
                    return;
                }
                // Le process est terminé : le flux atteint EOF (borné au cas où un petit-fils garde le tube).
                outputReader.join(2_000);
                int exit = process.exitValue();
                String out;
                boolean coupe;
                synchronized (output) {
                    out = output.toString();
                    // lecteur encore vivant (un petit-fils garde le tube) : flux coupé par le temps,
                    // traité comme un débordement (la fin du tampon peut être un début de secret)
                    coupe = deborde.get() || outputReader.isAlive();
                }
                if (exit == 0) {
                    succeed(run, exit, "stdout:" + Math.min(out.length(), MAX_OUTPUT), out, MAX_OUTPUT, coupe,
                            sorties(run, out, coupe, fichierSorties));
                } else {
                    fail(run, exit, out.isEmpty() ? "exit code " + exit : out, MAX_OUTPUT, coupe);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(run, null, "Interrompu");
            } catch (Exception e) {
                fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                ShellEnvironnement.supprimer(repertoire);
                if (run.getId() != null) {
                    processes.remove(run.getId());
                }
                if (fichierSorties != null) {
                    try {
                        java.nio.file.Files.deleteIfExists(fichierSorties);
                    } catch (IOException e) {
                        LOG.warn("Fichier de sorties {} non supprimé", fichierSorties);
                    }
                }
            }
        });
    }

    /** Sorties du run : lignes {@code ##sortie NOM=valeur} de stdout et fichier dédié (qui l'emporte à nom égal). */
    private static Map<String, String> sorties(Run run, String stdout, boolean coupe, java.nio.file.Path fichier) {
        Map<String, String> deStdout = SortiesShell.depuisStdout(stdout, coupe);
        Map<String, String> deFichier = Map.of();
        try {
            if (fichier != null && java.nio.file.Files.size(fichier) > 0) {
                try (java.io.InputStream in = java.nio.file.Files.newInputStream(fichier)) {
                    deFichier = SortiesShell.depuisFichier(
                            new String(in.readNBytes(SortiesShell.MAX_FICHIER), StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            LOG.warn("Run {} : fichier de sorties illisible ({})", run.getId(), e.toString());
        }
        return SortiesShell.fusion(deStdout, deFichier);
    }

    /**
     * Lit toute la sortie du process mais n'en conserve que {@code capacite} caractères
     * ({@link #MAX_OUTPUT} + marge de masquage des secrets), {@code deborde} passant à vrai si du
     * texte a été jeté :
     * l'excédent est jeté sans fermer le flux (fermer le tube provoquerait un SIGPIPE côté script).
     */
    private static void drain(Process process, StringBuilder output, int capacite, AtomicBoolean deborde) {
        try (Reader reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            char[] buf = new char[1024];
            int n;
            while ((n = reader.read(buf)) != -1) {
                synchronized (output) {
                    int room = capacite - output.length();
                    if (room > 0) {
                        output.append(buf, 0, Math.min(n, room));
                    }
                    if (n > room) {
                        deborde.set(true);
                    }
                }
            }
        } catch (IOException e) {
            // flux fermé par la destruction du process : rien à faire
        }
    }

    /** Tue le shell et ses descendants (un {@code sleep} lancé par le shell garderait sinon le tube ouvert). */
    private static void killTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    /** Arrêt réel du shell en cours (si encore vivant). */
    @Override
    public boolean abort(Run run) {
        if (run.getId() == null) {
            return false;
        }
        Process process = processes.remove(run.getId());
        if (process == null || !process.isAlive()) {
            return false;
        }
        killTree(process);
        LOG.info("Abort réel du shell du run {} ", run.getId());
        return true;
    }
}
