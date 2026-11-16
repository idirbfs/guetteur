package com.homelab.app.scheduler;

import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Orchestrateur du moteur : à chaque tick, génère puis fait avancer les
 * productions. Le lancement manuel repose sur le même chemin.
 */
@Service
public class Engine {

    private static final Logger log = LoggerFactory.getLogger(Engine.class);

    private final TriggerScheduler triggerScheduler;
    private final RunScheduler runScheduler;
    private final JobTriggerRepository triggerRepository;
    private final LeaseService leaseService;
    private final ClockService clock;
    private final SchedulerProperties properties;
    private final AlertService alertService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MetriquesRessources metriquesRessources;
    private final ReentrantLock tickLock = new ReentrantLock();

    public Engine(TriggerScheduler triggerScheduler, RunScheduler runScheduler,
                  JobTriggerRepository triggerRepository, LeaseService leaseService,
                  ClockService clock, SchedulerProperties properties, AlertService alertService) {
        this.triggerScheduler = triggerScheduler;
        this.runScheduler = runScheduler;
        this.triggerRepository = triggerRepository;
        this.leaseService = leaseService;
        this.clock = clock;
        this.properties = properties;
        this.alertService = alertService;
    }

    /** Un tick du moteur (appelé par le runner planifié et par les tests) : lease + génération + DAG + dépassements + réconciliation. */
    public void tick() {
        if (!tickLock.tryLock()) {
            return; // un tick est déjà en cours sur cette instance
        }
        try {
            // jalon 2 : seule l'instance porteuse du lease tick (2 répliques possibles)
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return;
            }
            Instant now = clock.now();
            triggerScheduler.computeProductions(now);
            runScheduler.advanceEnChaine();
            try {
                // détection des dépassements de durée : rapide, envoi asynchrone, ne doit pas interrompre le tick
                alertService.checkOverruns(clock.now());
            } catch (Exception e) {
                log.warn("Contrôle des dépassements de durée en échec", e);
            }
            runScheduler.reconcileOrphans();
            if (metriquesRessources != null) {
                metriquesRessources.synchroniser(); // jauges des ressources créées depuis le dernier tick
            }
        } catch (Exception e) {
            log.error("Echec du tick", e);
        } finally {
            tickLock.unlock();
        }
    }

    /**
     * Tick rapide : tant qu'une production est active, la fait avancer sans recalculer les déclencheurs ni
     * relancer les contrôles de durée et d'orphelins (réservés au tick complet). Même exclusion et même lease que
     * le tick complet. Sans production active : ne fait rien.
     *
     * @return vrai si un avancement a eu lieu
     */
    public boolean tickRapide() {
        return essayerAvancement() == ReveilMoteur.Resultat.AVANCE;
    }

    /** Comme {@link #tickRapide()}, en distinguant « rien à faire » de « un tick tourne déjà » (le réveil rejoue alors son signal). */
    public ReveilMoteur.Resultat essayerAvancement() {
        if (!tickLock.tryLock()) {
            return ReveilMoteur.Resultat.OCCUPE;
        }
        try {
            if (!runScheduler.hasActiveProductions() || !leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return ReveilMoteur.Resultat.RIEN;
            }
            runScheduler.advanceEnChaine();
            return ReveilMoteur.Resultat.AVANCE;
        } catch (Exception e) {
            log.error("Echec du tick rapide", e);
            return ReveilMoteur.Resultat.RIEN;
        } finally {
            tickLock.unlock();
        }
    }

    /** Lancement manuel d'un déclencheur (contourne calendrier et créneaux). */
    @Transactional
    public Production fire(Long triggerId) {
        JobTrigger trigger = triggerRepository.findById(triggerId)
                .orElseThrow(() -> new com.homelab.app.web.ResourceNotFoundException(
                        "Déclencheur introuvable : " + triggerId));
        Production production = triggerScheduler.fireNow(trigger, clock.now());
        runScheduler.advanceAfterCommit();
        return production;
    }
}
