package com.homelab.app.tempsreel;

import com.homelab.app.instance.InstancesServeur;
import com.homelab.app.scheduler.ClockService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Temps réel de l'écran des instances : chaque réplique relit chaque seconde l'état de TOUTES les instances (une ligne
 * par instance + un décompte groupé des runs locaux RUNNING) et, si quelque chose a changé, diffuse {@code
 * INSTANCE_UPDATED} à SES clients seulement. Pas d'outbox : chaque réplique observe la même base, et une réplique plus
 * ancienne n'a jamais à décoder ce type. Rien n'est lu tant qu'aucun client n'est connecté à la réplique.
 */
@Component
class AnnonceInstances {

    private static final Logger log = LoggerFactory.getLogger(AnnonceInstances.class);

    private final InstancesServeur instances;
    private final ConcentrateurSessions concentrateur;
    private final ClockService horloge;
    private final long periodeMs;
    private ScheduledExecutorService planif;
    private volatile String derniere;

    @Autowired
    AnnonceInstances(InstancesServeur instances, ConcentrateurSessions concentrateur, ClockService horloge,
                     TempsReelProperties proprietes) {
        this(instances, concentrateur, horloge, proprietes.getInstancesMs());
    }

    /** Période explicite (tests). */
    AnnonceInstances(InstancesServeur instances, ConcentrateurSessions concentrateur, ClockService horloge,
                     long periodeMs) {
        this.instances = instances;
        this.concentrateur = concentrateur;
        this.horloge = horloge;
        this.periodeMs = periodeMs;
    }

    @PostConstruct
    void demarrer() {
        if (periodeMs <= 0) {
            return;
        }
        planif = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "temps-reel-instances");
            t.setDaemon(true);
            return t;
        });
        planif.scheduleWithFixedDelay(this::observer, periodeMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (planif != null) {
            planif.shutdownNow();
        }
    }

    /** Une observation : diffuse si l'empreinte des instances a changé depuis la précédente. Ne lève jamais. */
    void observer() {
        try {
            if (concentrateur.nombre() == 0) {
                derniere = null; // le prochain client reçoit le premier changement observé
                return;
            }
            String empreinte = empreinte();
            if (empreinte.equals(derniere)) {
                return;
            }
            boolean premiere = derniere == null;
            derniere = empreinte;
            if (!premiere) {
                concentrateur.diffuser(EvenementTempsReel.instances().avecTs(horloge.now()));
            }
        } catch (RuntimeException e) {
            log.debug("Observation des instances en échec ({})", e.getClass().getSimpleName());
        }
    }

    /** Ce que l'écran affiche : état, vie, début de vidange et runs en cours de chaque instance (ordre stable). */
    String empreinte() {
        Map<String, Long> runs = instances.runsEnCours();
        StringBuilder sb = new StringBuilder();
        for (InstancesServeur.Instance i : instances.lister()) {
            sb.append(i.id()).append(':').append(i.etat()).append(':').append(instances.vivante(i)).append(':')
                    .append(i.vidangeDepuis()).append(':').append(runs.getOrDefault(i.id(), 0L)).append(';');
        }
        return sb.toString();
    }
}
