package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.RunStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Exécution locale : le payload du job est passé à /bin/sh -c <payload>. */
@Component
public class ShellExecutor extends ExecutorSupport implements RunExecutor {

    public static final Logger LOG = LoggerFactory.getLogger(ShellExecutor.class);

    private final ExecutorService workers;

    public ShellExecutor(RunStateService runState) {
        super(runState);
        this.workers = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "shell-executor");
            t.setDaemon(true);
            return t;
        });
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

                boolean finished = process.waitFor(Math.max(1, timeoutSeconds), java.util.concurrent.TimeUnit.SECONDS);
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
            }
        });
    }
}
