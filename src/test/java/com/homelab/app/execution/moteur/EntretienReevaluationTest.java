package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Filet 1 : réévaluation de sécurité des productions actives (magasin mémoire, horloge injectée). */
class EntretienReevaluationTest {

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_400_000L);

    MoteurRedisTest.Horloge horloge;
    MagasinMemoire magasin;
    SchedulerProperties props;
    MeterRegistry registry;
    EntretienMoteur entretien;

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        props = new SchedulerProperties();
        ClockService clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        registry = new SimpleMeterRegistry();
        MoteurRedisTest.Source source = new MoteurRedisTest.Source();
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("i1");
        GardeRedis garde = new GardeRedis(magasin, lease, clock, registry, source, new SchedulerMetrics(registry));
        entretien = new EntretienMoteur(magasin, source, List.of(), garde, clock, props, registry, "i1");
    }

    /** Production active, retirée de la file d'évaluation (simule un signal perdu). */
    private long productionSortieDeLaFile() {
        long p = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.RUNNING, 3, null),
                List.of(new EtatRun(p + 1, p, 10, 20, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.evaluee(p);
        return p;
    }

    private double reevalues() {
        return registry.counter("scheduler_moteur_orphelins_total", "motif", "reevaluation_periodique").count();
    }

    private Instant apresEcheance() {
        return T.plusSeconds(props.getMoteur().getReevaluationSecuriteS() + 1L);
    }

    @Test
    void uneProductionSortieDeLaFileEstReinscriteApresEcheance() {
        long p = productionSortieDeLaFile();
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, apresEcheance());
        assertThat(magasin.aEvaluer(apresEcheance(), 10)).contains(p);
        assertThat(reevalues()).isEqualTo(1);
    }

    @Test
    void avantEcheanceRienNEstReinscrit() {
        long p = productionSortieDeLaFile();
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, T.plusSeconds(props.getMoteur().getReevaluationSecuriteS() - 1L));
        assertThat(magasin.aEvaluer(T.plusSeconds(100_000), 10)).doesNotContain(p);
        assertThat(reevalues()).isZero();
    }

    @Test
    void unSignalPlusProcheGardeSonScore() {
        long p = productionSortieDeLaFile();
        magasin.reinscrire(p, T.plusSeconds(1));
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, apresEcheance());
        assertThat(magasin.aEvaluer(T.plusSeconds(1), 10)).contains(p);
        assertThat(magasin.aEvaluer(T, 10)).doesNotContain(p);
        assertThat(reevalues()).isZero();
    }

    @Test
    void uneProductionDejaInscriteAvecUnScorePlusTardifGardeSonScoreEtNEstPasComptee() {
        long p = productionSortieDeLaFile();
        Instant tard = T.plusSeconds(3600);
        magasin.reinscrire(p, tard);
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, apresEcheance());
        assertThat(magasin.aEvaluer(apresEcheance(), 10)).doesNotContain(p);
        assertThat(magasin.aEvaluer(tard, 10)).contains(p);
        assertThat(reevalues()).isZero();
    }

    @Test
    void uneProductionTermineeEntreLaPageEtLaReinscriptionNEstPasRessuscitee() {
        long p = productionSortieDeLaFile();
        magasin.transition(p, magasin.runs(p).get(0).id(), RunStatus.WAITING, RunStatus.SKIPPED, java.util.Map.of());
        assertThat(magasin.cloturer(p, ProductionStatus.DONE_OK, T)).isTrue();
        assertThat(magasin.reinscrireAbsentes(List.of(p), T)).isEmpty();
        assertThat(magasin.aEvaluer(T.plusSeconds(100_000), 10)).doesNotContain(p);
    }

    @Test
    void cinqMilleProductionsEnTroisPassagesSansReparcours() {
        props.getMoteur().setReevaluationLot(2000);
        for (int i = 0; i < 5000; i++) {
            productionSortieDeLaFile();
        }
        entretien.reevaluerActives(0, T);
        Instant echeance = apresEcheance();
        entretien.reevaluerActives(0, echeance);
        assertThat(reevalues()).isEqualTo(2000);
        entretien.reevaluerActives(0, echeance);
        assertThat(reevalues()).isEqualTo(4000);
        entretien.reevaluerActives(0, echeance);
        assertThat(reevalues()).isEqualTo(5000);
        assertThat(magasin.aEvaluer(echeance, 10_000)).hasSize(5000);
        // parcours terminé : pas de nouveau passage avant l'échéance suivante
        entretien.reevaluerActives(0, echeance);
        assertThat(reevalues()).isEqualTo(5000);
    }

    @Test
    void uneProductionFantomeEstRetireeDesIndexEtComptee() {
        long fantome = productionSortieDeLaFile();
        long chaine = fantome; // chaîne = id dans productionSortieDeLaFile
        long saine = productionSortieDeLaFile();
        magasin.reinscrire(fantome, T);
        magasin.oublierProductionPourTest(fantome); // le hash a disparu, les index restent
        assertThat(magasin.nombreProductionsActives(chaine)).isEqualTo(1);
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, apresEcheance());
        assertThat(magasin.nombreProductionsActives(chaine)).isZero();
        assertThat(magasin.productionsActives("0", 100).ids()).containsExactly(saine);
        assertThat(magasin.aEvaluer(apresEcheance(), 100)).doesNotContain(fantome);
        assertThat(registry.counter("scheduler_moteur_orphelins_total", "motif", "production_fantome").count()).isEqualTo(1);
        assertThat(magasin.nombreProductionsActives(saine)).isEqualTo(1);
    }
}
