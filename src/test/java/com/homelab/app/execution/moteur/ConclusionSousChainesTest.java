package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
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

/** Conclusion des runs SUB_CHAIN par la clôture de la fille, sans Spring. */
class ConclusionSousChainesTest {

    private static final AtomicLong IDS = new AtomicLong(1_000_000_800_000L);
    private static final LocalDate JOUR = LocalDate.of(2026, 11, 23);

    private final MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
    private MagasinMemoire magasin;
    private MoteurRedisTest.Source source;
    private ConclusionSousChaines conclusion;

    @BeforeEach
    void init() {
        magasin = new MagasinMemoire();
        source = new MoteurRedisTest.Source();
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        ClockService clock = new ClockService(horloge, new SchedulerProperties());
        GardeRedis garde = new GardeRedis(magasin, lease, clock, new SimpleMeterRegistry(), source,
                new SchedulerMetrics(new SimpleMeterRegistry()));
        conclusion = new ConclusionSousChaines(magasin, garde);
    }

    /** Run SUB_CHAIN RUNNING (tentative 1) dans sa production : renvoie {production, run}. */
    private long[] parent() {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, JOUR, 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SUB_CHAIN, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        assertThat(magasin.preparer(p, r, 0, horloge.maintenant)).isTrue();
        Prise prise = magasin.prendre(JobType.SUB_CHAIN, 100, 100, 0, "pod-a", horloge.maintenant).stream()
                .filter(x -> x.runId() == r).findFirst().orElseThrow();
        magasin.demarrerLot(List.of(prise), horloge.maintenant);
        assertThat(magasin.run(p, r).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        return new long[]{p, r};
    }

    /** Fille en cours (un run WAITING), créée par le run parent. */
    private long fille(long[] parent) {
        long f = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(f, f, JOUR, 0, ProductionStatus.PENDING, 1, null, parent[1], parent[0], 1L),
                List.of(new EtatRun(r, f, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        return f;
    }

    private void clore(long fille, ProductionStatus statut) {
        long r = magasin.runs(fille).get(0).id();
        RunStatus rs = statut == ProductionStatus.DONE_OK ? RunStatus.DONE_OK : statut == ProductionStatus.SKIPPED
                ? RunStatus.SKIPPED : statut == ProductionStatus.ABORTED ? RunStatus.ABORTED : RunStatus.DONE_KO;
        assertThat(magasin.transition(fille, r, RunStatus.WAITING, rs, java.util.Map.of())).isNotNull();
        assertThat(magasin.cloturer(fille, statut, horloge.maintenant)).isTrue();
    }

    private RunStatus statutParent(long[] parent) {
        return magasin.run(parent[0], parent[1]).orElseThrow().statut();
    }

    @Test
    void filleDoneOkConclutLeParentDoneOk() {
        long[] p = parent();
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
        conclusion.conclure(f); // fille en cours : sans effet
        assertThat(statutParent(p)).isEqualTo(RunStatus.RUNNING);
        clore(f, ProductionStatus.DONE_OK);
        conclusion.conclure(f);
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.attendants(f)).isEmpty();
    }

    @Test
    void filleDoneKoFaitEchouerLeParent() {
        long[] p = parent();
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
        clore(f, ProductionStatus.DONE_KO);
        conclusion.conclure(f);
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void filleDoneKoRelanceLeParentSiLeJobADesRetries() {
        long[] p = parent();
        source.fins.put(p[1], new SourceConfiguration.Fin(1, 0, true)); // job = run dans ce banc d'essai
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
        clore(f, ProductionStatus.DONE_KO);
        conclusion.conclure(f);
        assertThat(statutParent(p)).isEqualTo(RunStatus.PENDING); // nouvelle tentative planifiée
    }

    @Test
    void filleAbortedOuSkippedConclutDoneKoSansEssai() {
        for (ProductionStatus statut : List.of(ProductionStatus.SKIPPED)) { // ABORTED : le magasin ne le clôture pas avant le lot 12
            long[] p = parent();
            source.fins.put(p[1], new SourceConfiguration.Fin(3, 0, true));
            long f = fille(p);
            magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
            clore(f, statut);
            conclusion.conclure(f);
            assertThat(statutParent(p)).as(statut.name()).isEqualTo(RunStatus.DONE_KO);
        }
    }

    @Test
    void tentativePerimeeEstIgnoreeEtRetiree() {
        long[] p = parent();
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 7)); // le run est à la tentative 1
        clore(f, ProductionStatus.DONE_OK);
        conclusion.conclure(f);
        assertThat(statutParent(p)).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.attendants(f)).isEmpty();
    }

    @Test
    void conclusionRejoueeUneSeuleFois() {
        long[] p = parent();
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
        clore(f, ProductionStatus.DONE_OK);
        conclusion.conclure(f);
        conclusion.conclure(f);
        conclusion.rejouer();
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.fillesAConclure(100)).doesNotContain(f);
    }

    @Test
    void plusieursAttendantsSontTousConclus() {
        long[] p1 = parent();
        long[] p2 = parent();
        long f = fille(p1);
        magasin.attendreFille(f, new Attendant(p1[0], p1[1], 1));
        magasin.attendreFille(f, new Attendant(p2[0], p2[1], 1));
        clore(f, ProductionStatus.DONE_OK);
        conclusion.conclure(f);
        assertThat(statutParent(p1)).isEqualTo(RunStatus.DONE_OK);
        assertThat(statutParent(p2)).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void rejouerReprendUneConclusionInterrompue() {
        long[] p = parent();
        long f = fille(p);
        magasin.attendreFille(f, new Attendant(p[0], p[1], 1));
        clore(f, ProductionStatus.DONE_OK); // la clôture a ajouté la fille à aConclure, mais personne n'a conclu
        assertThat(magasin.fillesAConclure(100)).contains(f);
        conclusion.rejouer();
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.fillesAConclure(100)).doesNotContain(f);
    }

    /** Parent qui attend une fille déjà purgée du magasin (course : fille close et archivée avant l'inscription). */
    private ConclusionSousChaines avecArchive(java.util.function.LongFunction<java.util.Optional<ProductionStatus>> archive) {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        ClockService clock = new ClockService(horloge, new SchedulerProperties());
        GardeRedis garde = new GardeRedis(magasin, lease, clock, new SimpleMeterRegistry(), source,
                new SchedulerMetrics(new SimpleMeterRegistry()));
        return new ConclusionSousChaines(magasin, garde, archive);
    }

    @Test
    void filleAbsenteDuMagasinConclutLeParentSelonLArchive() {
        long[] p = parent();
        long fillePurgee = IDS.incrementAndGet(); // jamais présente dans le magasin
        assertThat(magasin.attendreFille(fillePurgee, new Attendant(p[0], p[1], 1))).isTrue();
        assertThat(magasin.fillesAConclure(100)).contains(fillePurgee);
        avecArchive(id -> java.util.Optional.of(ProductionStatus.DONE_OK)).rejouer();
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.fillesAConclure(100)).doesNotContain(fillePurgee);
    }

    @Test
    void filleAbsenteDuMagasinEtDeLArchiveFaitEchouerLeParent() {
        long[] p = parent();
        source.fins.put(p[1], new SourceConfiguration.Fin(3, 0, true));
        long fillePurgee = IDS.incrementAndGet();
        magasin.attendreFille(fillePurgee, new Attendant(p[0], p[1], 1));
        avecArchive(id -> java.util.Optional.empty()).rejouer();
        assertThat(statutParent(p)).isEqualTo(RunStatus.DONE_KO); // introuvable : échec sans nouvel essai
    }

    /** Un shard dont la lecture des filles échoue n'empêche pas la conclusion des filles de l'autre. */
    @Test
    void unShardEnPanneNeBloquePasLaConclusionDesAutres() {
        com.homelab.app.execution.MagasinExecutions facade = mock(com.homelab.app.execution.MagasinExecutions.class);
        com.homelab.app.execution.MagasinExecutions s0 = mock(com.homelab.app.execution.MagasinExecutions.class);
        com.homelab.app.execution.MagasinExecutions s1 = mock(com.homelab.app.execution.MagasinExecutions.class);
        when(facade.nombreDeShards()).thenReturn(2);
        when(facade.pourShard(0)).thenReturn(s0);
        when(facade.pourShard(1)).thenReturn(s1);
        when(facade.fillesAConclure(org.mockito.ArgumentMatchers.anyInt())).thenThrow(new RuntimeException("shard 0 en panne"));
        when(s0.fillesAConclure(org.mockito.ArgumentMatchers.anyInt())).thenThrow(new RuntimeException("shard 0 en panne"));
        when(s1.fillesAConclure(org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(42L));
        when(facade.production(42L)).thenReturn(java.util.Optional.empty());
        when(facade.attendants(42L)).thenReturn(List.of());
        ConclusionSousChaines c = new ConclusionSousChaines(facade, mock(GardeRedis.class));

        org.assertj.core.api.Assertions.assertThatCode(c::rejouer).doesNotThrowAnyException();
        org.mockito.Mockito.verify(facade).attendants(42L);
    }
}
