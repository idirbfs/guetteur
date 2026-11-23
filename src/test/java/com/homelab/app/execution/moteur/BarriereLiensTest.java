package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static com.homelab.app.execution.moteur.BarriereLiens.Issue.ATTENTE;
import static com.homelab.app.execution.moteur.BarriereLiens.Issue.NON_SATISFAITE;
import static com.homelab.app.execution.moteur.BarriereLiens.Issue.SATISFAITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Barrière des liens entre applications du moteur Redis, sans Spring (magasin mémoire, configuration factice). */
class BarriereLiensTest {

    private static final AtomicLong IDS = new AtomicLong(1_000_000_700_000L);
    private static final LocalDate JOUR = LocalDate.of(2026, 11, 23);
    private static final long A = 7001, A2 = 7002, B = 7010;

    private final MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
    private final SchedulerProperties props = new SchedulerProperties();
    private ClockService clock;
    private MagasinMemoire magasin;
    private Source source;
    private BarriereLiens barriere;

    static class Source extends MoteurRedisTest.Source {
        final Map<Long, List<LienEntrant>> liens = new HashMap<>();
        final Map<String, ProductionStatus> archive = new HashMap<>();

        @Override public List<LienEntrant> liensEntrants(long chaineId) { return liens.getOrDefault(chaineId, List.of()); }
        @Override public Optional<ProductionStatus> statutArchive(long chaineId, LocalDate date, int occurrence) {
            return Optional.ofNullable(archive.get(chaineId + "|" + date));
        }
    }

    @BeforeEach
    void init() {
        clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        source = new Source();
        barriere = new BarriereLiens(magasin, source, clock);
    }

    private void lien(long vers, long depuis, DependencyCondition c) {
        source.liens.computeIfAbsent(vers, k -> new ArrayList<>()).add(new SourceConfiguration.LienEntrant(depuis, c));
    }

    /** Production d'une chaîne : un run, production à ce statut (PENDING/RUNNING : le run reste WAITING). */
    private EtatProduction produire(long chaine, LocalDate date, int occurrence, ProductionStatus statut) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        boolean close = statut != ProductionStatus.PENDING && statut != ProductionStatus.RUNNING;
        RunStatus rs = !close ? RunStatus.WAITING : statut == ProductionStatus.DONE_KO ? RunStatus.DONE_KO
                : statut == ProductionStatus.SKIPPED ? RunStatus.SKIPPED : RunStatus.DONE_OK;
        EtatProduction etat = new EtatProduction(p, chaine, date, occurrence, ProductionStatus.PENDING, 1, null);
        magasin.creerProduction(etat, List.of(new EtatRun(r, p, r, r, JobType.SHELL, rs, 0, null, null, null, null, null, false, null)));
        if (close) {
            assertThat(magasin.cloturer(p, statut, horloge.maintenant)).isTrue();
        }
        return etat;
    }

    private EtatProduction b(LocalDate date, int occurrence) {
        return produire(B, date, occurrence, ProductionStatus.PENDING);
    }

    @Test
    void barriereBAttendA() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        produire(A, JOUR, 0, ProductionStatus.RUNNING);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(ATTENTE);
    }

    @Test
    void conditionSuccesSatisfaiteEtNonSatisfaite() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        produire(A, JOUR, 0, ProductionStatus.DONE_OK);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(SATISFAITE);
        produire(A, JOUR.minusDays(1), 0, ProductionStatus.DONE_KO);
        assertThat(barriere.evaluer(b(JOUR.minusDays(1), 0))).isEqualTo(NON_SATISFAITE);
    }

    @Test
    void conditionEchecSatisfaiteEtNonSatisfaite() {
        lien(B, A, DependencyCondition.ON_FAILURE);
        produire(A, JOUR, 0, ProductionStatus.DONE_KO);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(SATISFAITE);
        produire(A, JOUR.plusDays(1), 0, ProductionStatus.DONE_OK);
        assertThat(barriere.evaluer(b(JOUR.plusDays(1), 0))).isEqualTo(NON_SATISFAITE);
    }

    @Test
    void conditionToujoursSatisfaiteApresEchec() {
        lien(B, A, DependencyCondition.ALWAYS);
        produire(A, JOUR, 0, ProductionStatus.DONE_KO);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(SATISFAITE);
    }

    @Test
    void skippedNEstPasUnEchec() {
        produire(A, JOUR, 0, ProductionStatus.SKIPPED);
        lien(B, A, DependencyCondition.ON_FAILURE);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(NON_SATISFAITE);
        source.liens.clear();
        lien(B, A, DependencyCondition.ON_SUCCESS);
        assertThat(barriere.evaluer(b(JOUR, 1))).isEqualTo(NON_SATISFAITE);
        source.liens.clear();
        lien(B, A, DependencyCondition.ALWAYS);
        assertThat(barriere.evaluer(b(JOUR, 2))).isEqualTo(SATISFAITE);
    }

    @Test
    void predecesseurSansProductionPourUneDatePasseeEstSaute() {
        lien(B, A, DependencyCondition.ALWAYS);
        assertThat(barriere.evaluer(b(JOUR.minusDays(1), 0))).isEqualTo(NON_SATISFAITE);
    }

    @Test
    void predecesseurSansProductionPourUneDateEnCoursAttendEtProgrammeUnReveil() {
        lien(B, A, DependencyCondition.ALWAYS);
        EtatProduction prod = b(JOUR, 0);
        assertThat(barriere.evaluer(prod)).isEqualTo(ATTENTE);
        magasin.evaluee(prod.id());
        assertThat(barriere.evaluer(prod)).isEqualTo(ATTENTE);
        // pas de réveil immédiat, réveil au début du jour suivant
        assertThat(magasin.aEvaluer(horloge.maintenant, 100)).doesNotContain(prod.id());
        assertThat(magasin.aEvaluer(JOUR.plusDays(1).atStartOfDay(clock.zone()).toInstant(), 100)).contains(prod.id());
    }

    @Test
    void autreDateNeSatisfaitPas() {
        lien(B, A, DependencyCondition.ALWAYS);
        produire(A, JOUR.minusDays(1), 0, ProductionStatus.DONE_OK);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(ATTENTE);
    }

    @Test
    void memeOccurrenceDuPredecesseur() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        produire(A, JOUR, 0, ProductionStatus.DONE_OK);
        produire(A, JOUR, 1, ProductionStatus.RUNNING);
        assertThat(barriere.evaluer(b(JOUR, 1))).isEqualTo(ATTENTE); // B occ. 1 attend A occ. 1
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(SATISFAITE);
        // A n'a que l'occurrence 0 : B occ. 2 retombe dessus
        lien(B + 1, A2, DependencyCondition.ON_SUCCESS);
        produire(A2, JOUR, 0, ProductionStatus.DONE_OK);
        assertThat(barriere.evaluer(produire(B + 1, JOUR, 2, ProductionStatus.PENDING))).isEqualTo(SATISFAITE);
    }

    @Test
    void plusieursPredecesseursOnAttendTous() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        lien(B, A2, DependencyCondition.ON_SUCCESS);
        produire(A, JOUR, 0, ProductionStatus.DONE_KO); // déjà décisif
        produire(A2, JOUR, 0, ProductionStatus.RUNNING);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(ATTENTE);
    }

    @Test
    void filleDeSousChaineEtProductionRunningEchappentALaBarriere() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        EtatProduction fille = new EtatProduction(IDS.incrementAndGet(), B, JOUR, 0, ProductionStatus.PENDING, 1, null, 1L, 2L, 3L);
        assertThat(barriere.evaluer(fille)).isEqualTo(SATISFAITE);
        assertThat(barriere.evaluer(b(JOUR, 0).avecStatut(ProductionStatus.RUNNING))).isEqualTo(SATISFAITE);
        assertThat(magasin.dependantes(A, JOUR)).isEmpty();
    }

    @Test
    void finDeASansEvaluationPerdueEntreLectureEtInscription() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        EtatProduction a = produire(A, JOUR, 0, ProductionStatus.RUNNING);
        EtatProduction prod = b(JOUR, 0);
        magasin.evaluee(prod.id());
        assertThat(barriere.evaluer(prod)).isEqualTo(ATTENTE);
        assertThat(magasin.dependantes(A, JOUR)).contains(prod.id()); // inscrite avant la lecture
        // A se termine après la lecture : la clôture réinscrit B
        long run = magasin.runs(a.id()).get(0).id();
        magasin.transition(a.id(), run, RunStatus.WAITING, RunStatus.SKIPPED, Map.of());
        assertThat(magasin.cloturer(a.id(), ProductionStatus.DONE_OK, horloge.maintenant)).isTrue();
        assertThat(magasin.aEvaluer(horloge.maintenant, 100)).contains(prod.id());
    }

    @Test
    void sourceArchiveeLueHorsMagasin() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        source.archive.put(A + "|" + JOUR, ProductionStatus.DONE_OK);
        assertThat(barriere.evaluer(b(JOUR, 0))).isEqualTo(SATISFAITE);
        source.archive.put(A + "|" + JOUR.plusDays(1), ProductionStatus.DONE_KO);
        assertThat(barriere.evaluer(b(JOUR.plusDays(1), 0))).isEqualTo(NON_SATISFAITE);
    }

    // ---- bout en bout dans le moteur ----

    private MoteurRedis moteur(MoteurRedisTest.Executeur exec) {
        com.homelab.app.scheduler.LeaseService lease = mock(com.homelab.app.scheduler.LeaseService.class);
        return new MoteurRedis(magasin, source, List.of(exec), mock(MetriquesSla.class),
                new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
    }

    @Test
    void bDemarreQuandAEstCloturee() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        EtatProduction a = produire(A, JOUR, 0, ProductionStatus.PENDING);
        EtatProduction b = b(JOUR, 0);
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        MoteurRedis moteur = moteur(exec);

        moteur.cycle();
        long runA = magasin.runs(a.id()).get(0).id();
        long runB = magasin.runs(b.id()).get(0).id();
        assertThat(exec.lances).containsExactly(runA); // B attend
        assertThat(magasin.run(b.id(), runB).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);

        magasin.terminer(a.id(), runA, 1, RunStatus.DONE_OK, 0, null, horloge.maintenant);
        moteur.cycle(); // clôture de A, réveil de B
        moteur.cycle();
        assertThat(exec.lances).containsExactly(runA, runB);
    }

    @Test
    void bEstSauteeQuandLeLienNEstPasSatisfait() {
        lien(B, A, DependencyCondition.ON_SUCCESS);
        produire(A, JOUR, 0, ProductionStatus.DONE_KO);
        EtatProduction b = b(JOUR, 0);
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        moteur(exec).cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(magasin.production(b.id()).orElseThrow().statut()).isEqualTo(ProductionStatus.SKIPPED);
        assertThat(magasin.runs(b.id()).get(0).statut()).isEqualTo(RunStatus.SKIPPED);
    }
}
