package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Remise à l'heure des runs {@code AGENT} de tête, sur la réplique qui tient la session de l'agent (celle-ci n'est pas
 * forcément celle du moteur) : pendant la fenêtre d'anticipation ({@code scheduler.creneaux.anticipation-ms}), un balayage lit
 * en base les étapes de tête des productions anticipées des agents connectés ICI et
 * <ol>
 *   <li>programme, pour chaque couple (agent, créneau), un réveil local à l'instant du créneau : il demande à
 *       {@link RemiseDesRuns} une remise « à l'heure » sans passer par l'outbox du moteur (aucune dépendance au lease) ;</li>
 *   <li>prépare à l'avance les {@code LANCER} de ces runs (variables résolues par lot) et les garde dans {@link CacheLancers}.</li>
 * </ol>
 * Le balayage tourne toutes les {@code scheduler.agents.preparation-scan-ms} et à la création d'une production
 * ({@link ReveilRemiseParEvenement}, coalescé) ; les réveils ont leur propre fil pour qu'une préparation longue ne les retarde
 * pas. Tout ce qui est manqué (agent connecté après coup, balayage en retard) retombe sur le chemin normal : signal du moteur
 * puis relecture « filet ». Les {@code LANCER} préparés contiennent des secrets : jamais journalisés.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class PreparationAnticipee {

    private static final Logger log = LoggerFactory.getLogger(PreparationAnticipee.class);

    /** Marge ajoutée à l'anticipation pour l'horizon du balayage (ms). */
    private static final long MARGE_HORIZON_MS = 2000;

    private final AgentRegistry registre;
    private final RunRepository runs;
    private final VariableService variables;
    private final RemiseDesRuns remise;
    private final CacheLancers cache;
    private final ClockService horloge;
    private final SchedulerProperties proprietes;

    /** Réveils déjà programmés ({@code agent@créneau}), retirés quand ils ont servi. */
    private final Set<String> reveils = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean demande = new AtomicBoolean();
    private final ReentrantLock balayage = new ReentrantLock();
    private volatile ScheduledExecutorService filPreparation;
    private volatile ScheduledExecutorService filReveil;

    public PreparationAnticipee(AgentRegistry registre, RunRepository runs, VariableService variables,
                                RemiseDesRuns remise, CacheLancers cache, ClockService horloge,
                                SchedulerProperties proprietes) {
        this.registre = registre;
        this.runs = runs;
        this.variables = variables;
        this.remise = remise;
        this.cache = cache;
        this.horloge = horloge;
        this.proprietes = proprietes;
    }

    /** Demande un balayage sans attendre la période (production créée) ; les demandes en rafale n'en font qu'un. */
    public void demanderBalayage() {
        ScheduledExecutorService fil = filPreparation;
        if (fil == null || registre.nombre() == 0 || !demande.compareAndSet(false, true)) {
            return;
        }
        try {
            fil.execute(() -> {
                demande.set(false);
                balayer();
            });
        } catch (RejectedExecutionException e) {
            demande.set(false); // arrêt en cours
        }
    }

    /**
     * Un balayage : réveils puis préparation. Un seul à la fois (les autres appels reviennent aussitôt).
     *
     * @return nombre de LANCER préparés par ce balayage
     */
    public int balayer() {
        long anticipation = proprietes.getCreneaux().getAnticipationMs();
        Set<Long> agents = registre.agentsConnectesIci();
        if (anticipation <= 0 || agents.isEmpty() || !balayage.tryLock()) {
            return 0;
        }
        try {
            Instant maintenant = horloge.now();
            cache.purger(maintenant);
            List<Run> tetes = runs.tetesAnticipeesPourAgents(agents, maintenant,
                    maintenant.plusMillis(anticipation + MARGE_HORIZON_MS));
            if (tetes.isEmpty()) {
                return 0;
            }
            for (Run run : tetes) {
                programmerReveil(run.getJob().getAgentId(), run.getProduction().getScheduledAt());
            }
            List<Run> manquants = new ArrayList<>();
            for (Run run : tetes) {
                if (!cache.contient(run.getId())) {
                    manquants.add(run);
                }
            }
            int prepares = 0;
            for (int debut = 0; debut < manquants.size(); debut += RemiseDesRuns.TAILLE_LOT) {
                prepares += preparer(manquants.subList(debut, Math.min(manquants.size(), debut + RemiseDesRuns.TAILLE_LOT)),
                        maintenant);
            }
            if (prepares > 0) {
                log.debug("{} LANCER préparés à l'avance ({} en cache)", prepares, cache.taille());
            }
            return prepares;
        } catch (RuntimeException e) {
            log.warn("Balayage des productions anticipées en échec ({}) : chemin normal", e.getClass().getSimpleName());
            return 0;
        } finally {
            balayage.unlock();
        }
    }

    private int preparer(List<Run> lot, Instant maintenant) {
        // empreintes lues AVANT les variables : une modification entre les deux rend l'empreinte plus ancienne que le contenu,
        // donc le LANCER invalide à l'usage (jamais l'inverse)
        Map<Long, String> empreintes = variables.empreintes(lot);
        Map<Long, Map<String, String>> resolues = variables.resolveLot(lot);
        int n = 0;
        for (Run run : lot) {
            try {
                MessageAgent.Lancer lancer = remise.lancer(run, "prepare", resolues.get(run.getId()));
                cache.mettre(CacheLancers.de(run, lancer, empreintes.get(run.getId()), maintenant));
                n++;
            } catch (RuntimeException e) {
                // payload invalide ou autre : rien en cache, la remise traitera ce run comme avant (ni message ni valeur)
                log.debug("Run {} : LANCER non préparé ({})", run.getId(), e.getClass().getSimpleName());
            }
        }
        return n;
    }

    private void programmerReveil(Long agentId, Instant creneau) {
        ScheduledExecutorService fil = filReveil;
        if (fil == null || agentId == null || creneau == null || !reveils.add(agentId + "@" + creneau.toEpochMilli())) {
            return;
        }
        planifierReveil(fil, agentId, creneau);
    }

    private void planifierReveil(ScheduledExecutorService fil, Long agentId, Instant creneau) {
        long reste = Duration.between(horloge.now(), creneau).toMillis();
        try {
            fil.schedule(() -> reveiller(fil, agentId, creneau), Math.max(0, reste) + 1, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            reveils.remove(agentId + "@" + creneau.toEpochMilli()); // arrêt en cours
        }
    }

    private void reveiller(ScheduledExecutorService fil, Long agentId, Instant creneau) {
        if (horloge.now().isBefore(creneau)) {
            planifierReveil(fil, agentId, creneau); // horloge en retard sur le minuteur : jamais avant l'heure
            return;
        }
        reveils.remove(agentId + "@" + creneau.toEpochMilli());
        remise.signalerALHeure(agentId, creneau);
    }

    @PostConstruct
    void demarrer() {
        long periode = proprietes.getAgents().getPreparationScanMs();
        if (periode <= 0) {
            return;
        }
        filPreparation = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agents-preparation");
            t.setDaemon(true);
            return t;
        });
        filReveil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agents-reveil");
            t.setDaemon(true);
            return t;
        });
        filPreparation.scheduleWithFixedDelay(this::balayer, periode, periode, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (filPreparation != null) {
            filPreparation.shutdownNow();
        }
        if (filReveil != null) {
            filReveil.shutdownNow();
        }
    }
}
