package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.MagasinAgents.RunRef;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Garde des runs AGENT sur le magasin (mémoire) : remise, résultats par lancement, retries, accusés, échec avant remise. */
class GardeAgentsRedisTest {

    private static final AtomicLong IDS = new AtomicLong(1_000_000_300_000L);
    private static final long AGENT = 5L;

    MoteurRedisTest.Horloge horloge;
    MagasinMemoire magasin;
    GardeAgentsRedis garde;
    final Map<Long, SourceConfiguration.Fin> fins = new HashMap<>();

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        magasin = new MagasinMemoire();
        MoteurRedisTest.Source source = new MoteurRedisTest.Source();
        source.fins.putAll(fins);
        garde = new GardeAgentsRedis(magasin, magasin, new ClockService(horloge, new SchedulerProperties()), source,
                new SchedulerMetrics(new SimpleMeterRegistry()));
        sourceFins = source.fins;
    }

    Map<Long, SourceConfiguration.Fin> sourceFins;

    /** Run AGENT prêt dans la file de l'agent ; renvoie {production, run, job}. */
    private long[] pret(int retries) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        long job = IDS.incrementAndGet();
        sourceFins.put(job, new SourceConfiguration.Fin(retries, 30, true));
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, 1, job, JobType.AGENT, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.preparerPourAgent(p, r, 1, AGENT, horloge.maintenant);
        magasin.evaluee(p);
        return new long[]{p, r, job};
    }

    private String remettre(long[] x) {
        String lid = UUID.randomUUID().toString();
        assertThat(garde.remettreLot(AGENT, 5, List.of(new Remise(x[0], x[1], lid)))).containsExactly(new RunRef(x[0], x[1]));
        return lid;
    }

    private EtatRun lu(long[] x) {
        return magasin.run(x[0], x[1]).orElseThrow();
    }

    @Test
    void remiseParLotPoseLeLancementSansToucherLaBase() {
        long[] x = pret(0);
        String lid = remettre(x);
        assertThat(lu(x).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(garde.lancement(x[0], x[1]).orElseThrow().lancementId()).isEqualTo(lid);
        assertThat(garde.enCours(AGENT)).isEqualTo(1);
        assertThat(garde.enAttente(AGENT)).isZero();
    }

    @Test
    void remiseNonAcquitteeRemetLeRunEnFileEtNEnvoieRien() {
        long[] x = pret(0);
        magasin.simulerNonAcquittement(true);
        assertThat(garde.remettreLot(AGENT, 5, List.of(new Remise(x[0], x[1], "l1")))).isEmpty();
        assertThat(lu(x).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(garde.pretsPourAgent(AGENT, 5)).containsExactly(new RunRef(x[0], x[1]));
    }

    @Test
    void finiAppliqueSeulementSousLeBonLancement() {
        long[] x = pret(0);
        String lid = remettre(x);
        Instant fin = horloge.maintenant.plusSeconds(5);
        assertThat(garde.terminerAgent("autre", RunStatus.DONE_OK, 0, "ok", fin)).isFalse();
        assertThat(garde.terminerAgent(lid, RunStatus.DONE_OK, 0, "ok", fin)).isTrue();
        assertThat(lu(x).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu(x).fin()).isEqualTo(fin); // heure corrigée de l'agent
        // fin rejouée : sans effet
        assertThat(garde.terminerAgent(lid, RunStatus.DONE_OK, 0, "ok", fin)).isFalse();
        assertThat(garde.echecAgent(lid, 1, "ko", fin)).isFalse();
    }

    @Test
    void finDUnAncienLancementApresRetryEstIgnoree() {
        long[] x = pret(1);
        String premier = remettre(x);
        assertThat(garde.echecAgent(premier, 1, "ko", horloge.maintenant)).isTrue(); // retry planifié
        assertThat(lu(x).statut()).isEqualTo(RunStatus.PENDING);
        horloge.maintenant = horloge.maintenant.plusSeconds(31);
        magasin.relancerRetries(horloge.maintenant, 10);
        String second = remettre(x);
        assertThat(garde.terminerAgent(premier, RunStatus.DONE_OK, 0, "x", horloge.maintenant)).isFalse();
        assertThat(garde.terminerAgent(second, RunStatus.DONE_OK, 0, "x", horloge.maintenant)).isTrue();
    }

    @Test
    void echecSansRetryEstDoneKo() {
        long[] x = pret(0);
        String lid = remettre(x);
        assertThat(garde.echecAgent(lid, 2, "boom", horloge.maintenant)).isTrue();
        assertThat(lu(x).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu(x).code()).isEqualTo(2);
    }

    @Test
    void runArreteNeRecoitPlusDeResultat() {
        long[] x = pret(0);
        String lid = remettre(x);
        magasin.transition(x[0], x[1], RunStatus.RUNNING, RunStatus.ABORTED, Map.of());
        assertThat(garde.terminerAgent(lid, RunStatus.DONE_OK, 0, "ok", horloge.maintenant)).isFalse();
        assertThat(lu(x).statut()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void sortieLongueGardeLaFin() {
        long[] x = pret(0);
        String lid = remettre(x);
        String longue = "a".repeat(2000) + "FIN";
        garde.terminerAgent(lid, RunStatus.DONE_KO, 1, longue, horloge.maintenant);
        assertThat(lu(x).details()).hasSize(EtatRun.DETAILS_MAX).endsWith("FIN");
    }

    @Test
    void runEnEchecAvantRemiseEstDoneKo() {
        long[] x = pret(0);
        assertThat(garde.echecAvantRemise(x[0], x[1], "payload illisible")).isTrue();
        assertThat(lu(x).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(magasin.aEvaluer(horloge.maintenant, 10)).contains(x[0]);
        assertThat(garde.echecAvantRemise(x[0], x[1], "encore")).isFalse(); // plus PENDING
    }

    @Test
    void accusesEtRenvoi() {
        long[] x = pret(0);
        String lid = remettre(x);
        Instant plusTard = horloge.maintenant.plusSeconds(61);
        assertThat(garde.remisSansRecu(AGENT, plusTard)).containsExactly(new RunRef(x[0], x[1]));
        assertThat(garde.marquerRenvoi(lid, horloge.maintenant)).isFalse(); // remis à cet instant : pas encore dans la fenêtre
        horloge.maintenant = plusTard;
        assertThat(garde.marquerRenvoi(lid, plusTard)).isTrue();
        assertThat(garde.marquerRenvoi(lid, plusTard)).isFalse(); // un seul renvoi par fenêtre
        assertThat(garde.marquerRecu(AGENT, lid)).isTrue();
        assertThat(garde.marquerRenvoi(lid, plusTard.plusSeconds(120))).isFalse(); // jamais après RECU
        assertThat(garde.demarrageAgent(lid, plusTard, "123")).isTrue();
        assertThat(lu(x).debut()).isEqualTo(plusTard);
    }
}
