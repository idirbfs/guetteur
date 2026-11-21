package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.Simulation;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Jobs SIMULE (tests de charge, #127) : aucun processus, aucun thread, aucune entrée-sortie. Le run passe RUNNING par le
 * chemin habituel ({@link #start}, regroupable par lot), puis chaque passe d'avancement l'interroge ({@link #poll}) : une
 * fois {@code started_at + durée tirée} atteint, il réussit ou échoue (code 1) selon le tirage de {@link Simulation}.
 * Délai du job ({@code timeoutSeconds}) dépassé avant : échec code 124, comme les autres exécuteurs.
 *
 * <p>Tout le moteur reste réel (CAS, retries, propagation d'échec, lots, lease, temps réel) : seule l'exécution est
 * remplacée. Rien n'est gardé en mémoire : le tirage se recalcule depuis le run, donc un redémarrage ou un changement
 * de réplique n'interrompt rien. La précision de la fin est celle des passes d'avancement (tick rapide, 2 s).
 *
 * <p>Réservé aux environnements de test : actif seulement si {@code scheduler.simulation.enabled=true}. Sinon la
 * création d'un job SIMULE est refusée et un run existant échoue (« Aucun exécuteur disponible »).
 */
@Component
@ConditionalOnProperty(name = "scheduler.simulation.enabled", havingValue = "true")
public class SimuleExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SimuleExecutor.class);

    private final SchedulerProperties properties;
    private final ClockService clock;

    public SimuleExecutor(RunStateService runState, VariableService variableService, SchedulerProperties properties,
                          ClockService clock) {
        super(runState, variableService);
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public JobType type() {
        return JobType.SIMULE;
    }

    @Override
    public boolean sondeParPoll() {
        return true;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.debug("Run {} : CAS PENDING -> RUNNING perdu, simulation non lancée", run.getId());
        }
        // rien d'autre : la fin est constatée par poll()
    }

    /** Sans entrée-sortie : conclut le run si sa durée tirée (ou le délai du job) est écoulée. */
    @Override
    public boolean poll(Run run) {
        if (run.getId() == null || run.getStartedAt() == null) {
            return false;
        }
        Simulation.Parametres parametres;
        try {
            parametres = Simulation.lire(run.getJob().getTaskPayload());
        } catch (RuntimeException e) {
            fail(run, 400, e.getMessage());
            return true;
        }
        int tentative = run.getAttempt() == null ? 0 : run.getAttempt();
        Simulation.Tirage tirage = Simulation.tirer(parametres, run.getId(), tentative);
        Instant maintenant = clock.now();
        int delai = properties.timeoutDe(run.getJob().getTimeoutSeconds());
        Instant fin = run.getStartedAt().plusMillis(tirage.dureeMs());
        Instant limite = run.getStartedAt().plusSeconds(delai);
        if (limite.isBefore(fin) && !maintenant.isBefore(limite)) {
            fail(run, 124, "Délai dépassé (" + delai + " s) : durée simulée " + tirage.dureeMs() + " ms");
            return true;
        }
        if (maintenant.isBefore(fin)) {
            return false;
        }
        if (tirage.echec()) {
            fail(run, 1, "Échec simulé (durée " + tirage.dureeMs() + " ms, tentative " + tentative + ")");
        } else {
            succeed(run, 0, null, "Succès simulé (durée " + tirage.dureeMs() + " ms, tentative " + tentative + ")");
        }
        return true;
    }

    /** Rien à interrompre : le moteur passe le run ABORTED, plus aucun poll ne le concluera. */
    @Override
    public boolean abort(Run run) {
        return false;
    }
}
