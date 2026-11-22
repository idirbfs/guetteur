package com.homelab.app.scheduler.run;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Crée les voies d'avancement supplémentaires (#148, {@code scheduler.avancement-voies}) : des instances de {@link RunScheduler}
 * hors du contexte (même câblage, état de passe propre), rattachées au bean, qui reste la première voie et le point d'entrée
 * de tous les appelants. Une seule voie par défaut : rien n'est créé.
 */
@Component
class VoiesMoteur {

    private static final Logger log = LoggerFactory.getLogger(VoiesMoteur.class);

    private final RunScheduler premiere;
    private final SchedulerProperties properties;
    private final AutowireCapableBeanFactory fabrique;

    VoiesMoteur(RunScheduler premiere, SchedulerProperties properties, AutowireCapableBeanFactory fabrique) {
        this.premiere = premiere;
        this.properties = properties;
        this.fabrique = fabrique;
    }

    @PostConstruct
    void creer() {
        int k = properties.getAvancementVoies();
        if (k <= 1) {
            return;
        }
        List<RunScheduler> voies = new ArrayList<>();
        voies.add(premiere);
        for (int i = 1; i < k; i++) {
            voies.add(fabrique.createBean(RunScheduler.class));
        }
        premiere.definirVoies(voies);
        log.info("Avancement du moteur en {} voies parallèles", k);
    }
}
