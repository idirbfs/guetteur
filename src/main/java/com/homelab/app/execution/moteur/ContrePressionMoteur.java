package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.limites.ContrePression;
import com.homelab.app.scheduler.limites.EtatContrePression;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Contre-pression globale du moteur Redis (#259, spec {@code 2026-11-26-contre-pression-moteur-design.md}). Mesure, au plus
 * une fois par {@code fenetre-ms}, le retard moyen de démarrage observé par cette réplique (coût nul) et, seulement s'ils sont
 * réglés, les runs actifs (RUNNING + prêts en file) et les productions actives de tous les shards (comptes O(1) par shard),
 * puis met à jour l'état ({@link EtatContrePression}, hystérésis). Décision locale : seule la réplique qui détient le lease
 * crée les productions, et donc la consulte. Une mesure en échec ne change pas l'état.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ContrePressionMoteur implements ContrePression {

    private static final Logger log = LoggerFactory.getLogger(ContrePressionMoteur.class);

    private final MagasinExecutions magasin;
    private final ObservateurRetardDemarrage observateur;
    private final SchedulerProperties proprietes;
    private final EtatContrePression etat = new EtatContrePression();
    private Instant derniereMesure;
    private volatile long dernierRetardMs;

    public ContrePressionMoteur(MagasinExecutions magasin, ObservateurRetardDemarrage observateur,
                                SchedulerProperties proprietes, MeterRegistry registry) {
        this.magasin = magasin;
        this.observateur = observateur;
        this.proprietes = proprietes;
        Gauge.builder("scheduler_contre_pression_active", etat, e -> e.active() ? 1 : 0)
                .description("Contre-pression du moteur : 1 = créneaux CYCLIC ignorés (réplique qui détient le lease)")
                .register(registry);
        Gauge.builder("scheduler_contre_pression_retard_demarrage_ms", this, c -> c.dernierRetardMs)
                .description("Retard moyen de démarrage de la dernière mesure de la contre-pression (ms)")
                .register(registry);
    }

    @Override
    public synchronized boolean active(Instant maintenant) {
        SchedulerProperties.Moteur.ContrePression cfg = proprietes.getMoteur().getContrePression();
        if (!cfg.isEnabled()) {
            if (etat.active()) {
                log.info("Contre-pression du moteur désactivée par la configuration : les créneaux CYCLIC reprennent");
                etat.reinitialiser();
            }
            derniereMesure = null;
            return false;
        }
        if (derniereMesure == null || Duration.between(derniereMesure, maintenant).toMillis() >= cfg.getFenetreMs()
                || maintenant.isBefore(derniereMesure)) {
            mesurer(maintenant, cfg);
        }
        return etat.active();
    }

    private void mesurer(Instant maintenant, SchedulerProperties.Moteur.ContrePression cfg) {
        EtatContrePression.Mesure mesure;
        try {
            long retard = observateur.retardMoyen(maintenant, cfg.getFenetreMs());
            long runs = cfg.getPlafondRunsActifs() > 0 ? runsActifs() : -1;
            long productions = cfg.getPlafondProductionsActives() > 0 ? magasin.productionsActives() : -1;
            mesure = new EtatContrePression.Mesure(retard, runs, productions);
        } catch (RuntimeException e) {
            log.warn("Contre-pression : mesure impossible ({}), état inchangé", e.toString());
            return;
        }
        derniereMesure = maintenant;
        dernierRetardMs = mesure.retardMs();
        boolean avant = etat.active();
        Instant depuis = etat.depuis();
        boolean apres = etat.evaluer(mesure, maintenant, cfg);
        if (!avant && apres) {
            log.warn("Contre-pression du moteur ACTIVE ({}) : retard moyen de démarrage {} ms, runs actifs {}, productions"
                    + " actives {} ; les créneaux CYCLIC sont ignorés", etat.motif(), mesure.retardMs(),
                    lisible(mesure.runsActifs()), lisible(mesure.productionsActives()));
        } else if (avant && !apres) {
            log.warn("Contre-pression du moteur levée après {} s : retard moyen de démarrage {} ms, runs actifs {}, productions"
                    + " actives {}", Duration.between(depuis, maintenant).toSeconds(), mesure.retardMs(),
                    lisible(mesure.runsActifs()), lisible(mesure.productionsActives()));
        }
    }

    /** Runs RUNNING (index par instance) + runs prêts en file, tous types et tous shards. */
    private long runsActifs() {
        long enFile = 0;
        for (java.util.Map.Entry<JobType, Long> e : magasin.enFile().entrySet()) {
            enFile += e.getValue() == null ? 0 : e.getValue();
        }
        return magasin.enCoursTotal() + enFile;
    }

    private static String lisible(long v) {
        return v < 0 ? "non mesuré" : String.valueOf(v);
    }

    /** État courant, sans mesure (tests et diagnostic). */
    public EtatContrePression etat() {
        return etat;
    }
}
