package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Contrat commun des magasins d'exécution : rejoué pour chaque implémentation. */
public abstract class ContratMagasinExecutions {

    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100);

    protected abstract MagasinExecutions magasin();

    private static EtatProduction production(long id, long chaine, int occurrence) {
        return new EtatProduction(id, chaine, LocalDate.of(2026, 11, 23), occurrence, ProductionStatus.PENDING, 3,
                Instant.parse("2026-11-23T10:00:00Z"));
    }

    private static List<EtatRun> runs(long productionId, long premierId, int n) {
        List<EtatRun> liste = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            liste.add(new EtatRun(premierId + i, productionId, 10 + i, 20 + i, JobType.SHELL, RunStatus.WAITING, 0,
                    null, null, null, null, null, false, null));
        }
        return liste;
    }

    @Test
    void creerProductionPuisLire() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        assertThat(m.creerProduction(production(p, p, 0), runs(p, r, 2))).isEqualTo(p);
        assertThat(m.production(p)).contains(production(p, p, 0));
        List<EtatRun> lus = m.runs(p);
        assertThat(lus).hasSize(2);
        assertThat(lus).allSatisfy(x -> {
            assertThat(x.statut()).isEqualTo(RunStatus.WAITING);
            assertThat(x.tentative()).isZero();
        });
        assertThat(m.run(p, r)).contains(runs(p, r, 1).get(0));
    }

    @Test
    void idProductionRetrouveLaProductionCreee() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long chaine = IDS.incrementAndGet();
        LocalDate date = LocalDate.of(2026, 11, 23);
        assertThat(m.idProduction(chaine, date, 0)).isEmpty();
        m.creerProduction(production(p, chaine, 0), runs(p, IDS.addAndGet(10), 1));
        assertThat(m.idProduction(chaine, date, 0)).hasValue(p);
        assertThat(m.idProduction(chaine, date, 1)).isEmpty();
    }

    @Test
    void productionNonAnticipeeSansPrevueLe() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        EtatProduction sans = new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 3, null);
        assertThat(m.creerProduction(sans, runs(p, IDS.addAndGet(10), 1))).isEqualTo(p);
        assertThat(m.production(p)).contains(sans);
        assertThat(m.production(p).orElseThrow().prevueLe()).isNull();
    }

    @Test
    void secondeCreationMemeCleRefusee() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p1 = IDS.incrementAndGet();
        long p2 = IDS.incrementAndGet();
        assertThat(m.creerProduction(production(p1, chaine, 0), runs(p1, IDS.addAndGet(10), 1))).isEqualTo(p1);
        assertThat(m.creerProduction(production(p2, chaine, 0), runs(p2, IDS.addAndGet(10), 1))).isEqualTo(p1);
        assertThat(m.production(p2)).isEmpty();
        assertThat(m.runs(p2)).isEmpty();
    }

    @Test
    void creationRenvoieLIdCree() {
        long p = IDS.incrementAndGet();
        assertThat(magasin().creerProduction(production(p, IDS.incrementAndGet(), 0), runs(p, IDS.addAndGet(10), 1))).isEqualTo(p);
    }

    @Test
    void secondeCreationRenvoieLIdExistant() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p1 = IDS.incrementAndGet();
        long p2 = IDS.incrementAndGet();
        m.creerProduction(production(p1, chaine, 1), runs(p1, IDS.addAndGet(10), 1));
        assertThat(m.creerProduction(production(p2, chaine, 1), runs(p2, IDS.addAndGet(10), 1))).isEqualTo(p1);
        assertThat(m.production(p2)).isEmpty();
    }

    @Test
    void derniereOccurrenceSuitLeMaximum() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        assertThat(m.derniereOccurrence(chaine, LocalDate.of(2026, 11, 23))).isEmpty();
        long p0 = IDS.incrementAndGet();
        long p2 = IDS.incrementAndGet();
        m.creerProduction(production(p0, chaine, 0), runs(p0, IDS.addAndGet(10), 1));
        assertThat(m.derniereOccurrence(chaine, LocalDate.of(2026, 11, 23))).isEqualTo(OptionalInt.of(0));
        m.creerProduction(production(p2, chaine, 2), runs(p2, IDS.addAndGet(10), 1));
        assertThat(m.derniereOccurrence(chaine, LocalDate.of(2026, 11, 23))).isEqualTo(OptionalInt.of(2));
        assertThat(m.derniereOccurrence(chaine, LocalDate.of(2026, 11, 24))).isEmpty();
    }

    @Test
    void derniereOccurrenceNeRecule() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p2 = IDS.incrementAndGet();
        long p1 = IDS.incrementAndGet();
        m.creerProduction(production(p2, chaine, 2), runs(p2, IDS.addAndGet(10), 1));
        m.creerProduction(production(p1, chaine, 1), runs(p1, IDS.addAndGet(10), 1));
        assertThat(m.derniereOccurrence(chaine, LocalDate.of(2026, 11, 23))).isEqualTo(OptionalInt.of(2));
    }

    @Test
    void chaineActiveApresCreation() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        assertThat(m.chaineActive(chaine)).isFalse();
        long p = IDS.incrementAndGet();
        m.creerProduction(production(p, chaine, 0), runs(p, IDS.addAndGet(10), 1));
        assertThat(m.chaineActive(chaine)).isTrue();
    }

    @Test
    void runSauteParOperateurConserve() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        EtatRun saute = new EtatRun(r, p, 10, 20, JobType.SHELL, RunStatus.SKIPPED, 0, null, null, null, null, null,
                true, "saut prévu le 2026-11-23 par opérateur");
        m.creerProduction(production(p, IDS.incrementAndGet(), 0), List.of(saute));
        assertThat(m.run(p, r)).contains(saute);
    }

    @Test
    void detailsTropLongRefuse() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        EtatRun long_ = new EtatRun(IDS.addAndGet(10), p, 10, 20, JobType.SHELL, RunStatus.WAITING, 0, null, null, null,
                null, null, false, "x".repeat(501));
        assertThatThrownBy(() -> m.creerProduction(production(p, IDS.incrementAndGet(), 0), List.of(long_)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(m.production(p)).isEmpty();
    }

    @Test
    void transitionCasGagneUneSeuleFois() throws Exception {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        int fils = 16;
        ExecutorService pool = Executors.newFixedThreadPool(fils);
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<ResultatTransition>> res = new ArrayList<>();
        for (int i = 0; i < fils; i++) {
            res.add(pool.submit(() -> {
                depart.await();
                return m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of());
            }));
        }
        depart.countDown();
        int faites = 0;
        int perdues = 0;
        for (Future<ResultatTransition> f : res) {
            ResultatTransition t = f.get();
            if (t == ResultatTransition.FAITE) {
                faites++;
            } else if (t == ResultatTransition.PERDUE) {
                perdues++;
            }
        }
        pool.shutdown();
        assertThat(faites).isEqualTo(1);
        assertThat(perdues).isEqualTo(15);
        assertThat(m.run(p, r).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void transitionAppliqueLesChamps() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        assertThat(m.transition(p, r, RunStatus.WAITING, RunStatus.RUNNING,
                Map.of("tentative", "1", "debut", "2026-11-23T10:01:00Z", "instance", "pod-a", "code", "7", "motif", "ok")))
                .isEqualTo(ResultatTransition.FAITE);
        EtatRun lu = m.run(p, r).orElseThrow();
        assertThat(lu.tentative()).isEqualTo(1);
        assertThat(lu.debut()).isEqualTo(Instant.parse("2026-11-23T10:01:00Z"));
        assertThat(lu.instance()).isEqualTo("pod-a");
        assertThat(lu.code()).isEqualTo(7);
        assertThat(lu.motif()).isEqualTo("ok");
    }

    @Test
    void transitionRunInconnuAbsente() {
        MagasinExecutions m = magasin();
        assertThat(m.transition(IDS.incrementAndGet(), IDS.incrementAndGet(), RunStatus.WAITING, RunStatus.PENDING, Map.of()))
                .isEqualTo(ResultatTransition.ABSENTE);
    }

    @Test
    void transitionFaitePublieUnEvenement() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of());
        m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of()); // perdue : aucun événement
        List<Evenement> tous = m.evenements("0", 1000);
        assertThat(tous.stream().filter(e -> e.productionId() == p && e.runId() == r).toList())
                .extracting(Evenement::statut).containsExactly(RunStatus.PENDING);
        String dernier = tous.get(tous.size() - 1).id();
        assertThat(m.evenements(dernier, 10)).isEmpty();
    }

    @Test
    void aucunSecretNiPayloadDansLesChamps() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        assertThatThrownBy(() -> m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of("taskPayload", "x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of("secret", "x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(m.run(p, r).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void motifVideEstNul() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of("motif", "attente", "instance", "pod-a"));
        m.transition(p, r, RunStatus.PENDING, RunStatus.RUNNING, Map.of("motif", "", "instance", ""));
        EtatRun lu = m.run(p, r).orElseThrow();
        assertThat(lu.motif()).isNull();
        assertThat(lu.instance()).isNull();
    }

    // ---- lot 4 : files de prêts ----

    protected static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");

    /** Production non anticipée dont les runs (type donné) sont créés WAITING. */
    protected long productionPrete(MagasinExecutions m, JobType type, int n, Instant prevueLe) {
        long p = IDS.incrementAndGet();
        long premier = IDS.addAndGet(10);
        List<EtatRun> liste = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            liste.add(new EtatRun(premier + i, p, 10 + i, 20 + i, type, RunStatus.WAITING, 0, null, null, null, null, null,
                    false, null));
        }
        m.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 3, prevueLe), liste);
        return p;
    }

    @Test
    void creationInscritLaProductionAEvaluer() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        assertThat(m.aEvaluer(T0, 100)).contains(p);
    }

    @Test
    void productionAnticipeeNEstAEvaluerQuApresPrevueLe() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, T0.plusSeconds(60));
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(p);
        assertThat(m.aEvaluer(T0.plusSeconds(60), 100)).contains(p);
    }

    @Test
    void evalueeRetireLaProduction() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        m.evaluee(p);
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(p);
    }

    @Test
    void preparerPasseEnPendingEtMetEnFile() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.HTTP, 1, null);
        long r = m.runs(p).get(0).id();
        assertThat(m.preparer(p, r, 42, T0)).isTrue();
        assertThat(m.run(p, r).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(m.enFile(JobType.HTTP)).containsExactly(r);
        assertThat(m.evenements("0", 100)).anySatisfy(e -> {
            assertThat(e.runId()).isEqualTo(r);
            assertThat(e.statut()).isEqualTo(RunStatus.PENDING);
        });
    }

    @Test
    void preparerUnRunDejaPendingNeFaitRien() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.HTTP, 1, null);
        long r = m.runs(p).get(0).id();
        assertThat(m.preparer(p, r, 42, T0)).isTrue();
        assertThat(m.preparer(p, r, 42, T0)).isFalse();
        assertThat(m.enFile(JobType.HTTP)).containsExactly(r);
    }

    @Test
    void fileTrieeParScore() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SSH, 3, null);
        List<EtatRun> r = m.runs(p);
        m.preparer(p, r.get(0).id(), 5, T0);
        m.preparer(p, r.get(1).id(), 1, T0);
        m.preparer(p, r.get(2).id(), 3, T0);
        assertThat(m.enFile(JobType.SSH)).containsExactly(r.get(1).id(), r.get(2).id(), r.get(0).id());
    }

    // ---- lot 4 : prise des runs ----

    /** Production de n runs prêts (PENDING en file) du type donné, scores 0..n-1 dans l'ordre des ids. */
    protected List<EtatRun> prets(MagasinExecutions m, JobType type, int n) {
        long p = productionPrete(m, type, n, null);
        List<EtatRun> r = m.runs(p);
        for (int i = 0; i < n; i++) {
            assertThat(m.preparer(p, r.get(i).id(), i, T0)).isTrue();
        }
        return r;
    }

    @Test
    void prioriteHauteSortEnPremier() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 3, null);
        List<EtatRun> r = m.runs(p);
        m.preparer(p, r.get(0).id(), 30, T0);
        m.preparer(p, r.get(1).id(), 10, T0);
        m.preparer(p, r.get(2).id(), 20, T0);
        List<Prise> prises = m.prendre(JobType.SHELL, 10, 10, 0, "pod-a");
        assertThat(prises).extracting(Prise::runId).containsExactly(r.get(1).id(), r.get(2).id(), r.get(0).id());
        assertThat(prises).allSatisfy(x -> assertThat(x.productionId()).isEqualTo(p));
    }

    @Test
    void priseBorneeParLesPlaces() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 5);
        assertThat(m.prendre(JobType.SHELL, 10, 2, 0, "pod-a")).hasSize(2);
        assertThat(m.enFile(JobType.SHELL)).hasSize(3);
        assertThat(m.prendre(JobType.SHELL, 10, 0, 0, "pod-a")).isEmpty();
        assertThat(m.enFile(JobType.SHELL)).hasSize(3);
    }

    @Test
    void priseBorneeParLeLot() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 5);
        assertThat(m.prendre(JobType.SHELL, 3, 10, 0, "pod-a")).hasSize(3);
        assertThat(m.enFile(JobType.SHELL)).hasSize(2);
    }

    @Test
    void priseLaisseLeStatutPendingEtPoseLeJeton() {
        MagasinExecutions m = magasin();
        List<EtatRun> r = prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(x.jeton()).startsWith("pod-a:");
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(r.get(0).id());
    }

    @Test
    void limiteGlobaleK8sRespectee() {
        MagasinExecutions m = magasin();
        prets(m, JobType.K8S_JOB, 5);
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a")).hasSize(2);
        assertThat(m.k8sEnCours()).isEqualTo(2);
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a")).isEmpty();
        assertThat(m.enFile(JobType.K8S_JOB)).hasSize(3);
    }

    @Test
    void priseSautelEntreesPerimees() {
        MagasinExecutions m = magasin();
        List<EtatRun> r = prets(m, JobType.SHELL, 3);
        long p = r.get(0).productionId();
        assertThat(m.transition(p, r.get(0).id(), RunStatus.PENDING, RunStatus.RUNNING, Map.of())).isEqualTo(ResultatTransition.FAITE);
        List<Prise> prises = m.prendre(JobType.SHELL, 2, 2, 0, "pod-a");
        assertThat(prises).extracting(Prise::runId).containsExactly(r.get(1).id(), r.get(2).id());
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void priseVideAvecJetonUnique() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 2);
        List<Prise> prises = m.prendre(JobType.SHELL, 2, 2, 0, "pod-a");
        assertThat(prises).extracting(Prise::jeton).doesNotHaveDuplicates();
    }

    @Test
    void deuxPrisesConcurrentesNePrennentJamaisLeMemeRun() throws Exception {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 200);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch depart = new CountDownLatch(1);
            List<Future<List<Long>>> fs = new ArrayList<>();
            for (String instance : List.of("pod-a", "pod-b")) {
                fs.add(pool.submit(() -> {
                    depart.await();
                    List<Long> pris = new ArrayList<>();
                    List<Prise> lot;
                    do {
                        lot = m.prendre(JobType.SHELL, 7, 100, 0, instance);
                        lot.forEach(x -> pris.add(x.runId()));
                    } while (!lot.isEmpty());
                    return pris;
                }));
            }
            depart.countDown();
            List<Long> tous = new ArrayList<>();
            for (Future<List<Long>> f : fs) {
                tous.addAll(f.get());
            }
            assertThat(tous).hasSize(200).doesNotHaveDuplicates();
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- lot 4 : démarrage et remise ----

    @Test
    void demarrerPasseRunningEtIncrementeLaTentative() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        ResultatDemarrage res = m.demarrer(x.productionId(), x.runId(), x.jeton(), T0.plusMillis(250));
        assertThat(res.issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(r.tentative()).isEqualTo(1);
        assertThat(r.instance()).isEqualTo("pod-a");
        assertThat(r.debut()).isEqualTo(T0.plusMillis(250));
    }

    @Test
    void demarrerRefuseUnAutreJeton() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), "pod-b:999", T0).issue()).isEqualTo(ResultatDemarrage.Issue.PERDU);
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(r.tentative()).isZero();
    }

    @Test
    void demarrerUneSecondeFoisEstPerdu() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.PERDU);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().tentative()).isEqualTo(1);
    }

    @Test
    void demarrerCalculeLeRetardDepuisLaMiseEnFile() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0.plusMillis(1500)).retardMs()).isEqualTo(1500);
    }

    @Test
    void remettreEnFileRendLaTentativeEtLaFile() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        assertThat(m.remettreEnFile(x.productionId(), x.runId(), "pod-a", T0)).isTrue();
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(r.tentative()).isZero();
        assertThat(r.debut()).isNull();
        assertThat(r.instance()).isNull();
        assertThat(m.enFile(JobType.SHELL)).containsExactly(x.runId());
    }

    @Test
    void remettreEnFileIgnoreUnRunPrisParUneAutreInstance() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        assertThat(m.remettreEnFile(x.productionId(), x.runId(), "pod-b", T0)).isFalse();
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void remettreEnFileRendLeCompteurK8sEtLaPlace() {
        MagasinExecutions m = magasin();
        prets(m, JobType.K8S_JOB, 5);
        List<Prise> deux = m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a");
        assertThat(deux).hasSize(2);
        Prise x = deux.get(0);
        m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        assertThat(m.remettreEnFile(x.productionId(), x.runId(), "pod-a", T0)).isTrue();
        assertThat(m.k8sEnCours()).isEqualTo(1);
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a")).hasSize(1);
    }

    /** Magasin configuré pour ne jamais être acquitté par WAIT : rien ne démarre, le run revient en file. */
    protected void verifierNonAcquittement(MagasinExecutions m) {
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        ResultatDemarrage res = m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        assertThat(res.issue()).isEqualTo(ResultatDemarrage.Issue.NON_ACQUITTE);
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(r.tentative()).isZero();
        assertThat(r.debut()).isNull();
        assertThat(m.enFile(JobType.SHELL)).containsExactly(x.runId());
    }

    // ---- archive (lot 9) -----------------------------------------------------------------------------------------

    /** Pose des champs supplémentaires bruts sur la production et ses runs (ce que le lot 5 écrira à la clôture). */
    protected abstract void poserChamps(MagasinExecutions m, long productionId, Map<String, String> production,
                                        Map<Long, Map<String, String>> runs);

    private static final LocalDate JOUR = LocalDate.of(2026, 11, 23);

    /** Production terminée (DONE_OK) de {@code n} runs DONE_OK, chaîne et occurrence données. */
    private long terminee(MagasinExecutions m, long chaine, int occurrence, int n) {
        long p = IDS.incrementAndGet();
        long premier = IDS.addAndGet(10);
        List<EtatRun> liste = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            liste.add(new EtatRun(premier + i, p, 10 + i, 20 + i, JobType.SHELL, RunStatus.DONE_OK, 1,
                    Instant.parse("2026-11-23T10:00:00Z"), Instant.parse("2026-11-23T10:00:05Z"), "pod-a", 0, null, false, null));
        }
        m.creerProduction(new EtatProduction(p, chaine, JOUR, occurrence, ProductionStatus.DONE_OK, 3, null), liste);
        return p;
    }

    @Test
    void demandeArchivageLueUneSeuleFoisParConsommateur() {
        MagasinExecutions m = magasin();
        long p = terminee(m, IDS.incrementAndGet(), 0, 1);
        m.demanderArchivage(p);
        List<DemandeArchivage> a = m.aArchiver("pod-a", 10, 60_000);
        assertThat(a).extracting(DemandeArchivage::productionId).containsExactly(p);
        assertThat(m.aArchiver("pod-a", 10, 60_000)).isEmpty();
        assertThat(m.aArchiver("pod-b", 10, 60_000)).isEmpty();
        assertThat(m.archivesEnAttente()).isEqualTo(1);
    }

    @Test
    void demandeNonAcquitteeRedevientLisibleApresReclamation() throws Exception {
        MagasinExecutions m = magasin();
        long p = terminee(m, IDS.incrementAndGet(), 0, 1);
        m.demanderArchivage(p);
        assertThat(m.aArchiver("pod-a", 10, 50)).hasSize(1);
        Thread.sleep(120);
        assertThat(m.aArchiver("pod-b", 10, 50)).extracting(DemandeArchivage::productionId).containsExactly(p);
    }

    @Test
    void acquitterRetireLaDemande() {
        MagasinExecutions m = magasin();
        long p = terminee(m, IDS.incrementAndGet(), 0, 1);
        m.demanderArchivage(p);
        DemandeArchivage d = m.aArchiver("pod-a", 10, 0).get(0);
        m.acquitterArchivage(d.id());
        assertThat(m.archivesEnAttente()).isZero();
        assertThat(m.aArchiver("pod-b", 10, 0)).isEmpty();
    }

    @Test
    void aArchiverRespecteLeNombreDemande() {
        MagasinExecutions m = magasin();
        for (int i = 0; i < 5; i++) {
            m.demanderArchivage(terminee(m, IDS.incrementAndGet(), 0, 1));
        }
        assertThat(m.aArchiver("pod-a", 3, 60_000)).hasSize(3);
        assertThat(m.aArchiver("pod-a", 3, 60_000)).hasSize(2);
    }

    @Test
    void lireArchivableRendRunsEtChamps() {
        MagasinExecutions m = magasin();
        long p = terminee(m, IDS.incrementAndGet(), 0, 2);
        long r1 = m.runs(p).get(0).id();
        poserChamps(m, p, Map.of("fin", "2026-11-23T10:00:09Z", "enErreur", "1", "messageErreur", "boum"),
                Map.of(r1, Map.of("sortie", "pod-x", "retardMs", "42")));
        ProductionArchivable a = m.lireArchivable(p).orElseThrow();
        assertThat(a.production().id()).isEqualTo(p);
        assertThat(a.production().statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(a.champs()).containsEntry("fin", "2026-11-23T10:00:09Z").containsEntry("messageErreur", "boum");
        assertThat(a.runs()).hasSize(2);
        assertThat(a.runs().get(0).run().id()).isEqualTo(r1);
        assertThat(a.runs().get(0).champs()).containsEntry("sortie", "pod-x").containsEntry("retardMs", "42");
        assertThat(a.runs().get(1).champs().get("sortie")).isNull();
        assertThat(m.lireArchivable(p + 999_999)).isEmpty();
    }

    @Test
    void purgerSupprimeLaProductionEtLaRetireDesActives() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p = terminee(m, chaine, 0, 2);
        assertThat(m.chaineActive(chaine)).isTrue();
        assertThat(m.purger(p, 3600)).isTrue();
        assertThat(m.production(p)).isEmpty();
        assertThat(m.runs(p)).isEmpty();
        assertThat(m.lireArchivable(p)).isEmpty();
        assertThat(m.chaineActive(chaine)).isFalse();
        assertThat(m.aEvaluer(Instant.parse("2030-01-01T00:00:00Z"), 100)).doesNotContain(p);
        assertThat(m.productionsDeLaChaine(chaine)).isEmpty();
    }

    @Test
    void purgerGardeUniqueEtDerniereDurantLaGardeSeulement() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p = terminee(m, chaine, 0, 1);
        assertThat(m.purger(p, 3600)).isTrue();
        assertThat(m.idProduction(chaine, JOUR, 0)).hasValue(p);
        assertThat(m.derniereOccurrence(chaine, JOUR)).isEqualTo(OptionalInt.of(0));
        long q = terminee(m, chaine, 1, 1);
        assertThat(m.purger(q, 0)).isTrue();
        assertThat(m.idProduction(chaine, JOUR, 1)).isEmpty();
        assertThat(m.derniereOccurrence(chaine, JOUR)).isEmpty();
    }

    @Test
    void derniereDUneOccurrencePlusRecenteNExpirePas() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p0 = terminee(m, chaine, 0, 1);
        long p1 = terminee(m, chaine, 1, 1);
        assertThat(m.purger(p0, 0)).isTrue();
        assertThat(m.derniereOccurrence(chaine, JOUR)).isEqualTo(OptionalInt.of(1));
        assertThat(m.idProduction(chaine, JOUR, 0)).isEmpty();
        assertThat(m.idProduction(chaine, JOUR, 1)).hasValue(p1);
    }

    @Test
    void purgerRefuseUneProductionNonTerminale() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        m.creerProduction(production(p, IDS.incrementAndGet(), 0), runs(p, IDS.addAndGet(10), 1));
        assertThat(m.purger(p, 0)).isFalse();
        assertThat(m.production(p)).isPresent();
        assertThat(m.runs(p)).hasSize(1);
    }

    @Test
    void productionsDeLaChaineEtSuppressionTotale() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long autre = IDS.incrementAndGet();
        long terminee = terminee(m, chaine, 0, 2);
        long active = IDS.incrementAndGet();
        m.creerProduction(production(active, chaine, 1), runs(active, IDS.addAndGet(10), 1));
        long etrangere = terminee(m, autre, 0, 1);
        assertThat(m.productionsDeLaChaine(chaine)).extracting(EtatProduction::id).containsExactlyInAnyOrder(terminee, active);
        assertThat(m.supprimerProductionsDeLaChaine(chaine)).isEqualTo(3);
        assertThat(m.productionsDeLaChaine(chaine)).isEmpty();
        assertThat(m.production(terminee)).isEmpty();
        assertThat(m.production(active)).isEmpty();
        assertThat(m.chaineActive(chaine)).isFalse();
        assertThat(m.idProduction(chaine, JOUR, 0)).isEmpty();
        assertThat(m.derniereOccurrence(chaine, JOUR)).isEmpty();
        assertThat(m.production(etrangere)).isPresent();
    }

    @Test
    void rejeuDeCreationNeLaisseAucuneProductionFantomeDansLIndexDeLaChaine() {
        MagasinExecutions m = magasin();
        long chaine = IDS.incrementAndGet();
        long p1 = IDS.incrementAndGet();
        long p2 = IDS.incrementAndGet();
        m.creerProduction(production(p1, chaine, 0), runs(p1, IDS.addAndGet(10), 1));
        m.creerProduction(production(p2, chaine, 0), runs(p2, IDS.addAndGet(10), 1));
        assertThat(m.productionsDeLaChaine(chaine)).extracting(EtatProduction::id).containsExactly(p1);
    }
}
