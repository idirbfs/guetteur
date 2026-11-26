package com.homelab.app.instance;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Arrêt propre de l'instance (spec {@code 2026-11-18-arret-propre-design.md} §2). Une vidange : plus de lease moteur (donc
 * plus aucun lancement, l'autre réplique devient leader), readiness {@code REFUSING_TRAFFIC}, sessions des agents fermées
 * (ils se reconnectent ailleurs, leurs scripts continuent), puis attente de la fin des runs locaux lancés par l'instance,
 * au plus {@code scheduler.vidange.max-secondes} ; au-delà, abort puis échec par le chemin normal (retries).
 *
 * <p>Déclenchée par l'arrêt du contexte (SIGTERM) : phase la plus haute, donc AVANT l'arrêt en douceur du serveur web
 * (la sonde de vie et l'API restent servies pendant l'attente). Ou par l'opérateur : la demande est écrite dans
 * {@code instance_serveur} et lue au battement ; la vidange tourne alors sur un fil à part et finit en {@code VIDEE}.
 */
@Component
public class VidangeInstance implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(VidangeInstance.class);
    private static final long ATTENTE_ABORT_MS = 10_000;

    private final LeaseService lease;
    private final InstancesServeur instances;
    private final RunRepository runs;
    private final RunStateService runState;
    private final ObjectProvider<AgentRegistry> agents;
    private final ApplicationEventPublisher evenements;
    private final SchedulerProperties.Vidange proprietes;
    private final Map<JobType, RunExecutor> executeurs;
    /** Types exécutés dans la JVM : ni remis à un agent, ni interrogés par poll (K8S_JOB, SUB_CHAIN, FILE_WATCH). */
    private final Set<JobType> locaux;

    private volatile boolean demarree;
    private final AtomicBoolean arret = new AtomicBoolean();
    /** Vidange manuelle en cours ou terminée (l'instance vit encore). */
    private final AtomicBoolean manuelle = new AtomicBoolean();
    private ScheduledExecutorService battement;

    public VidangeInstance(LeaseService lease, InstancesServeur instances, RunRepository runs, RunStateService runState,
                           ObjectProvider<AgentRegistry> agents, ApplicationEventPublisher evenements,
                           SchedulerProperties proprietes, List<RunExecutor> executeurs) {
        this.lease = lease;
        this.instances = instances;
        this.runs = runs;
        this.runState = runState;
        this.agents = agents;
        this.evenements = evenements;
        this.proprietes = proprietes.getVidange();
        this.executeurs = executeurs.stream().collect(Collectors.toMap(RunExecutor::type, e -> e, (a, b) -> a));
        Set<JobType> l = EnumSet.noneOf(JobType.class);
        executeurs.stream().filter(e -> !e.remiseExterne() && !e.sondeParPoll()).forEach(e -> l.add(e.type()));
        this.locaux = l;
    }

    /** Types de runs exécutés dans la JVM de l'instance (attendus par la vidange, orphelins si l'instance meurt). */
    public Set<JobType> typesLocaux() {
        return locaux;
    }

    // ------------------------------------------------------------------ cycle de vie

    @Override
    public void start() {
        // Redémarrable : Spring 7 met en pause (stop) puis relance (start) un contexte de test mis en cache.
        arret.set(false);
        manuelle.set(false);
        instances.enregistrer(lease.instanceId(), pod());
        battement = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "instance-battement");
            t.setDaemon(true);
            return t;
        });
        long periode = Math.max(1, proprietes.getBattementSecondes());
        battement.scheduleWithFixedDelay(this::battre, periode, periode, TimeUnit.SECONDS);
        demarree = true;
        log.info("Instance {} inscrite (vidange au plus {} s à l'arrêt)", lease.instanceId(), proprietes.getMaxSecondes());
    }

    /** SIGTERM / arrêt du contexte : vidange puis ARRETEE. Bloquant, dans la limite de la phase d'arrêt. */
    @Override
    public void stop() {
        if (!arret.compareAndSet(false, true)) {
            return;
        }
        if (!proprietes.isALArret()) {
            if (battement != null) {
                battement.shutdownNow();
            }
            demarree = false;
            return;
        }
        try {
            vidanger("arrêt de l'instance");
        } finally {
            if (battement != null) {
                battement.shutdownNow();
            }
            try {
                instances.changerEtat(lease.instanceId(), InstancesServeur.Etat.ARRETEE);
            } catch (RuntimeException e) {
                log.warn("Instance {} : état ARRETEE non écrit ({})", lease.instanceId(), e.getMessage());
            }
            demarree = false;
            log.info("Instance {} arrêtée", lease.instanceId());
        }
    }

    @Override
    public boolean isRunning() {
        return demarree;
    }

    /** Plus haute phase : arrêtée en premier, avant le serveur web (arrêt en douceur) et les pools du moteur. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    // ------------------------------------------------------------------ battement et demandes de l'opérateur

    void battre() {
        try {
            InstancesServeur.Etat etat = instances.battre(lease.instanceId());
            if (arret.get()) {
                return;
            }
            if (etat == InstancesServeur.Etat.VIDANGE_DEMANDEE && manuelle.compareAndSet(false, true)) {
                Thread t = new Thread(this::vidangeManuelle, "instance-vidange");
                t.setDaemon(true);
                t.start();
            } else if (etat == InstancesServeur.Etat.ACTIVE && manuelle.get()) {
                reprendre();
            } else if (etat == null) {
                instances.enregistrer(lease.instanceId(), pod()); // ligne supprimée (ménage) : réinscription
            }
            instances.oublierLesAnciennes();
        } catch (RuntimeException e) {
            log.warn("Battement de l'instance {} en échec ({})", lease.instanceId(), e.getMessage());
        }
    }

    private void vidangeManuelle() {
        vidanger("vidange demandée par l'opérateur");
        if (!arret.get() && manuelle.get() && instances.etat(lease.instanceId()) == InstancesServeur.Etat.VIDANGE) {
            instances.changerEtat(lease.instanceId(), InstancesServeur.Etat.VIDEE);
            log.info("Instance {} vidée : plus aucun run local, elle peut être arrêtée", lease.instanceId());
        }
    }

    /** Fin d'une vidange manuelle (l'opérateur a remis l'instance ACTIVE) : lease et trafic de nouveau acceptés. */
    private void reprendre() {
        manuelle.set(false);
        lease.sortirDeVidange();
        AvailabilityChangeEvent.publish(evenements, this, ReadinessState.ACCEPTING_TRAFFIC);
        log.info("Instance {} reprise : elle accepte de nouveau le lease et le trafic", lease.instanceId());
    }

    // ------------------------------------------------------------------ vidange

    /** Vidange : idempotente, bloquante jusqu'à la fin des runs locaux de l'instance ou l'expiration du délai. */
    void vidanger(String motif) {
        String moi = lease.instanceId();
        log.info("Instance {} en vidange ({}) : plus aucun lancement", moi, motif);
        lease.entrerEnVidange();
        AvailabilityChangeEvent.publish(evenements, this, ReadinessState.REFUSING_TRAFFIC);
        try {
            instances.changerEtat(moi, InstancesServeur.Etat.VIDANGE);
        } catch (RuntimeException e) {
            log.warn("Instance {} : état VIDANGE non écrit ({})", moi, e.getMessage());
        }
        AgentRegistry registre = agents.getIfAvailable();
        if (registre != null) {
            registre.fermerToutesLesSessions("instance en vidange");
        }
        long fin = System.nanoTime() + Duration.ofSeconds(Math.max(0, proprietes.getMaxSecondes())).toNanos();
        long restants = restants(moi);
        long dernierLog = 0;
        while (restants > 0 && System.nanoTime() < fin && (arret.get() || manuelle.get())) {
            if (System.nanoTime() - dernierLog > TimeUnit.SECONDS.toNanos(30)) {
                log.info("Instance {} en vidange : {} run(s) local(aux) en cours", moi, restants);
                dernierLog = System.nanoTime();
            }
            if (!dormir(1000)) {
                break; // arrêt forcé (fil interrompu) : la réconciliation des orphelins prendra le relais
            }
            restants = restants(moi);
        }
        if (restants > 0 && (arret.get() || manuelle.get())) {
            arreterLesRestants(moi, motif);
        }
    }

    private long restants(String moi) {
        if (locaux.isEmpty()) {
            return 0;
        }
        try {
            return runs.compterRunningLancesPar(moi, locaux);
        } catch (RuntimeException e) {
            log.warn("Vidange : décompte des runs impossible ({})", e.getMessage());
            return 0; // base injoignable : rien à attendre, les runs seront réconciliés comme orphelins
        }
    }

    /** Délai dépassé : processus arrêtés, puis échec (retries) des runs qui ne se sont pas conclus d'eux-mêmes. */
    private void arreterLesRestants(String moi, String motif) {
        List<Run> enCours = runs.runningLancesPar(moi, locaux);
        log.warn("Instance {} : délai de vidange de {} s dépassé, {} run(s) arrêté(s)", moi, proprietes.getMaxSecondes(),
                enCours.size());
        for (Run r : enCours) {
            RunExecutor e = executeurs.get(r.getJob().getType());
            try {
                if (e != null) {
                    e.abort(r);
                }
            } catch (RuntimeException ex) {
                log.warn("Run {} : abort impossible ({})", r.getId(), ex.getMessage());
            }
        }
        // l'exécuteur conclut normalement un processus tué (code de sortie) : on lui en laisse le temps
        // 0 s de vidange (tests, arrêt immédiat voulu) : pas d'attente de la conclusion par l'exécuteur non plus
        long attente = proprietes.getMaxSecondes() <= 0 ? 0
                : Math.min(ATTENTE_ABORT_MS, Math.max(1000L, proprietes.getMaxSecondes() * 1000L));
        long fin = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(attente);
        while (restants(moi) > 0 && System.nanoTime() < fin && dormir(500)) {
            // attente de la conclusion par l'exécuteur
        }
        for (Run r : runs.runningLancesPar(moi, locaux)) {
            try {
                runState.echouerSiLanceePar(r.getId(), moi, 143, "Arrêté : " + motif + " (instance " + moi
                        + ", délai de vidange de " + proprietes.getMaxSecondes() + " s dépassé)");
            } catch (RuntimeException ex) {
                log.warn("Run {} : échec non écrit ({}) ; il sera réconcilié comme orphelin", r.getId(), ex.getMessage());
            }
        }
    }

    /** Faux si le fil a été interrompu. */
    private static boolean dormir(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String pod() {
        String env = System.getenv("HOSTNAME");
        if (env != null && !env.isBlank()) {
            return env;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "inconnu";
        }
    }
}
