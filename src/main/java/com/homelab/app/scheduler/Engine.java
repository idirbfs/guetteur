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
    private final ReentrantLock tickLock = new ReentrantLock();

    public Engine(TriggerScheduler triggerScheduler, RunScheduler runScheduler,
                  JobTriggerRepository triggerRepository) {
        this.triggerScheduler = triggerScheduler;
        this.runScheduler = runScheduler;
        this.triggerRepository = triggerRepository;
    }

    /** Un tick du moteur (appelé par le runner planifié et pour les tests). */
    public void tick() {
        if (!tickLock.tryLock()) {
            return; // un tick est déjà en cours
        }
        try {
            Instant now = Instant.now();
            triggerScheduler.computeProductions(now);
            runScheduler.advance();
        } catch (Exception e) {
            log.error("Echec du tick", e);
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
        Production production = triggerScheduler.fireNow(trigger, Instant.now());
        runScheduler.advance();
        return production;
    }
}
