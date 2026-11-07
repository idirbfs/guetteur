package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import org.springframework.stereotype.Component;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Exécution locale : le payload du job est passé à /bin/sh -c <payload>. */
@Component
public class ShellExecutor extends ExecutorSupport implements RunExecutor {

    public static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ShellExecutor.class);

    // Registre des process vivants pour abort réel (run id -> process)
    private final Map<Long, Process> processes = new ConcurrentHashMap<>();

    private final ExecutorService workers = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "shell-executor");
        t.setDaemon(true);
        return t;
    });

    public ShellExecutor(RunStateService runState) {
        super(runState);
    }

    @Override
    public JobType type() {
        return JobType.SHELL;
    }

    @Override
    public void dispatch(Run run) {
        start(run);
        String payload = run.getJob().getTaskPayload();
        int timeoutSeconds = run.getJob().getTimeoutSeconds() != null
                ? run.getJob().getTimeoutSeconds() : 3600;

        workers.submit(() -> {
            try {
                ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", payload == null ? "" : payload);
                pb.redirectErrorStream(true);
                Process process = pb.start();
                if (run.getId() != null) {
                    processes.put(run.getId(), process);
                } else {
                    LOG.warn("Run sans identifiant, abort impossible pour {} ", run.getJob().getName());
                }

                StringBuilder output = new StringBuilder();
                try (Reader reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                    char[] buf = new char[1024];
                    int n;
                    while ((n = reader.read(buf)) != -1) {
                        output.append(buf, 0, n);
                        if (output.length() > 24_000) {
                            break;
                        }
                    }
                }

                boolean finished = process.waitFor(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    fail(run, 124, "Timeout d'exécution (" + Duration.ofSeconds(timeoutSeconds) + ")");
                    return;
                }
                int exit = process.exitValue();
                String out = output.toString();
                if (exit == 0) {
                    succeed(run, exit, "stdout:" + out.length(), out);
                } else {
                    fail(run, exit, out.isEmpty() ? "exit code " + exit : out);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(run, null, "Interrompu");
            } catch (Exception e) {
                fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                if (run.getId() != null) {
                    processes.remove(run.getId());
                }
            }
        });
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
        process.destroyForcibly();
        LOG.info("Abort réel du shell du run {} ", run.getId());
        return true;
    }
}
