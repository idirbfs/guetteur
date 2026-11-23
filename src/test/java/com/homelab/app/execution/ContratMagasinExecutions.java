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
    void finDuFluxApresLeDernierEvenementEtLectureVide() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        String avant = m.finDuFlux();
        m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of());
        String apres = m.finDuFlux();
        assertThat(apres).isNotEqualTo(avant);
        assertThat(m.evenements(avant, 10)).extracting(Evenement::id).containsExactly(apres);
        assertThat(m.evenements(apres, 10)).isEmpty();
    }

    @Test
    void finDuFluxVideEstZero() {
        assertThat(magasin().finDuFlux()).isEqualTo("0-0");
    }

    @Test
    void evenementDeTransitionSansContexteDansLeFlux() {
        MagasinExecutions m = magasin();
        long p = IDS.incrementAndGet();
        long r = IDS.addAndGet(10);
        m.creerProduction(production(p, p, 0), runs(p, r, 1));
        m.transition(p, r, RunStatus.WAITING, RunStatus.PENDING, Map.of());
        Evenement e = m.evenements("0", 1000).stream().filter(x -> x.runId() == r).findFirst().orElseThrow();
        assertThat(e.chaineId()).isZero();
        assertThat(e.environnement()).isNull();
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

    // ---- lot 5 : fins, retries, correspondance run -> production ----

    /** Un run du type donné, démarré (RUNNING, tentative 1) par pod-a ; la production est retirée de aEvaluer. */
    protected Prise enCours(MagasinExecutions m, JobType type) {
        prets(m, type, 1);
        Prise x = m.prendre(type, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        m.evaluee(x.productionId());
        return x;
    }

    @Test
    void terminerPasseDoneOkEtPoseLesChamps() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, "ok", T0.plusSeconds(5)))
                .isEqualTo(ResultatTransition.FAITE);
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.fin()).isEqualTo(T0.plusSeconds(5));
        assertThat(r.code()).isZero();
        assertThat(r.details()).isEqualTo("ok");
        assertThat(m.evenements("0", 1000)).anyMatch(e -> e.runId() == x.runId() && e.statut() == RunStatus.DONE_OK);
    }

    @Test
    void terminerSansTentativeConclutLeRunRunning() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.terminer(x.productionId(), x.runId(), null, RunStatus.DONE_KO, 2, "ko", T0)).isEqualTo(ResultatTransition.FAITE);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void terminerUneTentativePerimeeEstPerdue() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.terminer(x.productionId(), x.runId(), 2, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.PERDUE);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void terminerDeuxFoisLaMemeFinEstPerdueLaSeconde() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.FAITE);
        assertThat(m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_KO, 1, null, T0)).isEqualTo(ResultatTransition.PERDUE);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void terminerUnRunAbortedEstPerdu() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.transition(x.productionId(), x.runId(), RunStatus.RUNNING, RunStatus.ABORTED, Map.of());
        assertThat(m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.PERDUE);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void terminerUnRunInconnuEstAbsent() {
        assertThat(magasin().terminer(1, 2, 1, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.ABSENTE);
    }

    @Test
    void terminerRendLaPlaceK8s() {
        MagasinExecutions m = magasin();
        prets(m, JobType.K8S_JOB, 2);
        List<Prise> deux = m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a");
        for (Prise x : deux) {
            m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        }
        assertThat(m.k8sEnCours()).isEqualTo(2);
        m.terminer(deux.get(0).productionId(), deux.get(0).runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        assertThat(m.k8sEnCours()).isEqualTo(1);
        m.terminer(deux.get(1).productionId(), deux.get(1).runId(), 1, RunStatus.DONE_KO, 1, null, T0);
        assertThat(m.k8sEnCours()).isZero();
        // une fin perdue ne rend rien
        m.terminer(deux.get(1).productionId(), deux.get(1).runId(), 1, RunStatus.DONE_KO, 1, null, T0);
        assertThat(m.k8sEnCours()).isZero();
    }

    @Test
    void terminerReinscritLaProductionAEvaluer() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(x.productionId());
        m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        assertThat(m.aEvaluer(T0, 100)).contains(x.productionId());
    }

    @Test
    void terminerPerduNeReinscritPasLaProduction() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.terminer(x.productionId(), x.runId(), 7, RunStatus.DONE_OK, 0, null, T0);
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(x.productionId());
    }

    @Test
    void terminerRefuseUnDetailsTropLong() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThatThrownBy(() -> m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, "x".repeat(501), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> m.terminer(x.productionId(), x.runId(), 1, RunStatus.PENDING, 0, null, T0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryRemetLeRunPendingSansLeMettreEnFile() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.planifierRetry(x.productionId(), x.runId(), 1, 3, "échec", T0, T0.plusSeconds(60)))
                .isEqualTo(ResultatTransition.FAITE);
        EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(r.tentative()).isEqualTo(1);
        assertThat(r.code()).isEqualTo(3);
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(x.productionId());
    }

    @Test
    void relancerRetriesNeRemetQuApresEcheance() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.planifierRetry(x.productionId(), x.runId(), 1, 3, null, T0, T0.plusSeconds(60));
        assertThat(m.relancerRetries(T0.plusSeconds(59), 100)).isZero();
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
        assertThat(m.relancerRetries(T0.plusSeconds(60), 100)).isEqualTo(1);
        assertThat(m.enFile(JobType.SHELL)).containsExactly(x.runId());
        assertThat(m.relancerRetries(T0.plusSeconds(120), 100)).isZero();
        // le nouvel essai se prend et se démarre comme un premier : tentative 2
        Prise y = m.prendre(JobType.SHELL, 1, 1, 0, "pod-b").get(0);
        assertThat(m.demarrer(y.productionId(), y.runId(), y.jeton(), T0.plusSeconds(61)).issue())
                .isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        assertThat(m.run(y.productionId(), y.runId()).orElseThrow().tentative()).isEqualTo(2);
    }

    @Test
    void relancerRetriesIgnoreUnRunQuiNEstPlusPending() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.planifierRetry(x.productionId(), x.runId(), 1, 3, null, T0, T0.plusSeconds(60));
        m.transition(x.productionId(), x.runId(), RunStatus.PENDING, RunStatus.ABORTED, Map.of());
        assertThat(m.relancerRetries(T0.plusSeconds(60), 100)).isZero();
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void retryPerimeEstPerdu() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.planifierRetry(x.productionId(), x.runId(), 2, 3, null, T0, T0.plusSeconds(60)))
                .isEqualTo(ResultatTransition.PERDUE);
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void retryRendLaPlaceK8s() {
        MagasinExecutions m = magasin();
        prets(m, JobType.K8S_JOB, 1);
        Prise x = m.prendre(JobType.K8S_JOB, 1, 1, 5, "pod-a").get(0);
        m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        m.planifierRetry(x.productionId(), x.runId(), 1, 1, null, T0, T0.plusSeconds(10));
        assertThat(m.k8sEnCours()).isZero();
    }

    @Test
    void correspondanceRunProductionSeulementPendantRunning() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 3);
        List<Prise> prises = m.prendre(JobType.SHELL, 3, 3, 0, "pod-a");
        Prise fin = prises.get(0);
        Prise retry = prises.get(1);
        Prise remise = prises.get(2);
        assertThat(m.productionDuRun(fin.runId())).isEmpty();
        for (Prise x : prises) {
            m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
            assertThat(m.productionDuRun(x.runId())).hasValue(x.productionId());
        }
        m.terminer(fin.productionId(), fin.runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        m.planifierRetry(retry.productionId(), retry.runId(), 1, 1, null, T0, T0.plusSeconds(1));
        m.remettreEnFile(remise.productionId(), remise.runId(), "pod-a", T0);
        for (Prise x : prises) {
            assertThat(m.productionDuRun(x.runId())).isEmpty();
        }
    }

    @Test
    void referencerSiRunningSeulementRunning() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.K8S_JOB);
        assertThat(m.referencerSiRunning(x.productionId(), x.runId(), "k8s-job:ns/job-1")).isTrue();
        m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        assertThat(m.referencerSiRunning(x.productionId(), x.runId(), "k8s-job:ns/job-2")).isFalse();
    }

    // ---- lot 5 : clôture, erreur d'application, prises périmées ----

    @Test
    void demarrerPasseLaProductionEnRunning() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.production(x.productionId()).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void cloturerRefuseTantQuUnRunEstActif() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        assertThat(m.cloturer(x.productionId(), ProductionStatus.DONE_OK, T0)).isFalse();
        assertThat(m.production(x.productionId()).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m.chaineActive(x.productionId())).isTrue();
    }

    @Test
    void cloturerRefuseUnRunWaiting() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 2, null);
        List<EtatRun> r = m.runs(p);
        m.transition(p, r.get(0).id(), RunStatus.WAITING, RunStatus.SKIPPED, Map.of());
        assertThat(m.cloturer(p, ProductionStatus.DONE_OK, T0)).isFalse();
        m.transition(p, r.get(1).id(), RunStatus.WAITING, RunStatus.SKIPPED, Map.of());
        assertThat(m.cloturer(p, ProductionStatus.DONE_OK, T0)).isTrue();
    }

    @Test
    void cloturerPasseLaProductionEtLaRetireDesActives() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_KO, 1, null, T0);
        assertThat(m.cloturer(x.productionId(), ProductionStatus.DONE_KO, T0.plusSeconds(3))).isTrue();
        assertThat(m.production(x.productionId()).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(m.chaineActive(x.productionId())).isFalse();
        assertThat(m.aEvaluer(T0, 100)).doesNotContain(x.productionId());
        assertThat(m.aArchiver()).contains(x.productionId());
    }

    @Test
    void cloturerDeuxFoisEstRefuse() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        assertThat(m.cloturer(x.productionId(), ProductionStatus.DONE_OK, T0)).isTrue();
        assertThat(m.cloturer(x.productionId(), ProductionStatus.DONE_KO, T0)).isFalse();
        assertThat(m.production(x.productionId()).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(m.aArchiver().stream().filter(id -> id == x.productionId())).hasSize(1);
    }

    @Test
    void cloturerRefuseUneCibleNonTerminale() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        assertThatThrownBy(() -> m.cloturer(p, ProductionStatus.RUNNING, T0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void marquerEnErreurConserveLePremierMessage() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        assertThat(m.enErreur(p)).isFalse();
        assertThat(m.marquerEnErreur(p, "premier")).isTrue();
        assertThat(m.marquerEnErreur(p, "second")).isFalse();
        assertThat(m.enErreur(p)).isTrue();
        assertThat(m.messageErreur(p)).hasValue("premier");
        assertThat(m.marquerEnErreur(-1, "inconnue")).isFalse();
        assertThatThrownBy(() -> m.marquerEnErreur(p, "x".repeat(501))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void priseNonDemarreeRedevientPrenableApresLeDelai() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0).get(0);
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(29), 30_000, 100)).isZero();
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(30), 30_000, 100)).isEqualTo(1);
        assertThat(m.enFile(JobType.SHELL)).containsExactly(x.runId());
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(90), 30_000, 100)).isZero();
        // l'ancien porteur du jeton ne peut plus démarrer ; un nouveau porteur le peut
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0.plusSeconds(31)).issue())
                .isEqualTo(ResultatDemarrage.Issue.PERDU);
        Prise y = m.prendre(JobType.SHELL, 1, 1, 0, "pod-b", T0.plusSeconds(32)).get(0);
        assertThat(m.demarrer(y.productionId(), y.runId(), y.jeton(), T0.plusSeconds(32)).issue())
                .isEqualTo(ResultatDemarrage.Issue.DEMARRE);
    }

    @Test
    void priseDemarreeNEstJamaisReprise() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0).get(0);
        m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(600), 30_000, 100)).isZero();
        assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void priseAbandonneeSurUnRunArreteNEstPasRemiseEnFile() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0).get(0);
        m.transition(x.productionId(), x.runId(), RunStatus.PENDING, RunStatus.ABORTED, Map.of());
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(60), 30_000, 100)).isZero();
        assertThat(m.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void priseK8sReprisRendLeCompteur() {
        MagasinExecutions m = magasin();
        prets(m, JobType.K8S_JOB, 2);
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a", T0)).hasSize(2);
        assertThat(m.k8sEnCours()).isEqualTo(2);
        assertThat(m.reprendrePrisesPerimees(T0.plusSeconds(60), 30_000, 100)).isEqualTo(2);
        assertThat(m.k8sEnCours()).isZero();
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 2, "pod-a", T0.plusSeconds(61))).hasSize(2);
    }

    // ---- lot 5 : démarrage par lot ----

    @Test
    void demarrerLotRenvoieUnResultatParPriseDansLOrdre() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 4);
        List<Prise> prises = m.prendre(JobType.SHELL, 4, 4, 0, "pod-a");
        List<ResultatDemarrage> res = m.demarrerLot(prises, T0.plusMillis(100));
        assertThat(res).hasSize(4).allSatisfy(r -> assertThat(r.issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE));
        for (Prise x : prises) {
            assertThat(m.run(x.productionId(), x.runId()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        }
        assertThat(m.demarrerLot(List.of(), T0)).isEmpty();
    }

    @Test
    void demarrerLotUnePriseEnConflitEstPerdue() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 3);
        List<Prise> prises = m.prendre(JobType.SHELL, 3, 3, 0, "pod-a");
        List<Prise> lot = List.of(prises.get(0), new Prise(prises.get(1).productionId(), prises.get(1).runId(), "pod-b:999"),
                prises.get(2));
        List<ResultatDemarrage> res = m.demarrerLot(lot, T0);
        assertThat(res.stream().map(ResultatDemarrage::issue)).containsExactly(ResultatDemarrage.Issue.DEMARRE,
                ResultatDemarrage.Issue.PERDU, ResultatDemarrage.Issue.DEMARRE);
        assertThat(m.run(prises.get(1).productionId(), prises.get(1).runId()).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
    }

    /** Magasin configuré pour ne jamais être acquitté : tout le lot revient en file, rien ne démarre. */
    protected void verifierNonAcquittementDeLot(MagasinExecutions m) {
        prets(m, JobType.SHELL, 3);
        List<Prise> prises = m.prendre(JobType.SHELL, 3, 3, 0, "pod-a");
        List<ResultatDemarrage> res = m.demarrerLot(prises, T0);
        assertThat(res).hasSize(3).allSatisfy(r -> assertThat(r.issue()).isEqualTo(ResultatDemarrage.Issue.NON_ACQUITTE));
        for (Prise x : prises) {
            EtatRun r = m.run(x.productionId(), x.runId()).orElseThrow();
            assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
            assertThat(r.tentative()).isZero();
        }
        assertThat(m.enFile(JobType.SHELL)).hasSize(3);
    }

    // ---- lot 5 : réinscription et détails d'une transition ----

    @Test
    void reinscrireRemetLaProductionAEvaluerALInstant() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        m.evaluee(p);
        assertThat(m.aEvaluer(T0.plusSeconds(100), 1000)).doesNotContain(p);
        m.reinscrire(p, T0.plusSeconds(10));
        assertThat(m.aEvaluer(T0.plusSeconds(9), 1000)).doesNotContain(p);
        assertThat(m.aEvaluer(T0.plusSeconds(10), 1000)).contains(p);
    }

    @Test
    void reinscrireNeRepousseJamaisUneEvaluationPlusProche() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null); // à évaluer dès maintenant (score 0)
        m.reinscrire(p, T0.plusSeconds(50));
        assertThat(m.aEvaluer(T0, 1000)).contains(p);
    }

    @Test
    void transitionPeutPoserLesDetailsBornes() {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        long r = m.runs(p).get(0).id();
        assertThat(m.transition(p, r, RunStatus.WAITING, RunStatus.SKIPPED, Map.of("details", "Porte ET : fausse", "fin", T0.toString())))
                .isEqualTo(ResultatTransition.FAITE);
        assertThat(m.run(p, r).orElseThrow().details()).isEqualTo("Porte ET : fausse");
        assertThat(m.run(p, r).orElseThrow().fin()).isEqualTo(T0);
        assertThatThrownBy(() -> m.transition(p, r, RunStatus.SKIPPED, RunStatus.SKIPPED, Map.of("details", "x".repeat(501))))
                .isInstanceOf(IllegalArgumentException.class);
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

    // ---- Lot 6 : échéances de suivi des runs

    @Test
    void echeancesDuesNeRendQueLesEchues() {
        MagasinExecutions m = magasin();
        String a = Echeance.timeout(1, 2, 1);
        m.programmerEcheances(Map.of(a, T0.plusSeconds(60)));
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(59), 100)).isEmpty();
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(60), 100)).containsExactly(a);
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(600), 100)).isEmpty();
        assertThat(m.echeancesProgrammees()).isEmpty();
    }

    @Test
    void echeancesDuesRespecteLaBorneEtLOrdre() {
        MagasinExecutions m = magasin();
        String tard = Echeance.timeout(1, 3, 1);
        String tot = Echeance.timeout(1, 2, 1);
        String milieu = Echeance.timeout(1, 4, 1);
        m.programmerEcheances(Map.of(tard, T0.plusSeconds(30), tot, T0.plusSeconds(10), milieu, T0.plusSeconds(20)));
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(100), 2)).containsExactly(tot, milieu);
        assertThat(m.echeancesProgrammees()).containsExactly(tard);
    }

    @Test
    void programmerEcheanceDeplaceLeMembre() {
        MagasinExecutions m = magasin();
        String a = Echeance.timeout(1, 2, 1);
        m.programmerEcheances(Map.of(a, T0.plusSeconds(10)));
        m.programmerEcheances(Map.of(a, T0.plusSeconds(100)));
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(50), 10)).isEmpty();
        assertThat(m.retirerEcheancesDues(T0.plusSeconds(100), 10)).containsExactly(a);
    }

    @Test
    void echeanceRetireeUneSeuleFois() throws Exception {
        MagasinExecutions m = magasin();
        m.programmerEcheances(Map.of(Echeance.timeout(1, 2, 1), T0));
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<List<String>>> res = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            res.add(pool.submit(() -> {
                depart.await();
                return m.retirerEcheancesDues(T0.plusSeconds(1), 10);
            }));
        }
        depart.countDown();
        int total = 0;
        for (Future<List<String>> f : res) {
            total += f.get().size();
        }
        pool.shutdown();
        assertThat(total).isEqualTo(1);
    }

    @Test
    void echeancesDeSuiviNeGenentPasLesRetries() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        m.planifierRetry(x.productionId(), x.runId(), 1, 3, null, T0, T0.plusSeconds(60));
        m.programmerEcheances(Map.of(Echeance.timeout(9, 9, 1), T0)); // échue, en tête de son zset
        assertThat(m.relancerRetries(T0.plusSeconds(60), 1)).isEqualTo(1);
        assertThat(m.echeancesProgrammees()).containsExactly(Echeance.timeout(9, 9, 1)); // non touchée par les retries
    }

    // ---- Lot 6 : battement d'instance, index des runs en cours, verrou

    @Test
    void instanceVivanteApresBattementEtMorteApresLeTtl() throws Exception {
        MagasinExecutions m = magasin();
        Instant maintenant = Instant.now();
        assertThat(m.instanceVivante("pod-x", maintenant)).isFalse();
        m.battreInstance("pod-x", 1, maintenant);
        assertThat(m.instanceVivante("pod-x", maintenant)).isTrue();
        Thread.sleep(1300);
        assertThat(m.instanceVivante("pod-x", Instant.now())).isFalse();
    }

    @Test
    void runDemarreEstDansLIndexDeSonInstance() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL); // instance pod-a
        assertThat(m.instancesAvecRunsEnCours()).contains("pod-a");
        assertThat(m.runsEnCours("pod-a")).containsExactly(new MagasinExecutions.RefRun(x.productionId(), x.runId()));
        assertThat(m.runsEnCours("pod-b")).isEmpty();
    }

    @Test
    void runTermineRetryOuRemisSortDeLIndex() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 3);
        List<Prise> prises = m.prendre(JobType.SHELL, 3, 3, 0, "pod-a");
        for (Prise x : prises) {
            m.demarrer(x.productionId(), x.runId(), x.jeton(), T0);
        }
        assertThat(m.runsEnCours("pod-a")).hasSize(3);
        m.terminer(prises.get(0).productionId(), prises.get(0).runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        m.planifierRetry(prises.get(1).productionId(), prises.get(1).runId(), 1, 1, null, T0, T0.plusSeconds(5));
        m.remettreEnFile(prises.get(2).productionId(), prises.get(2).runId(), "pod-a", T0);
        assertThat(m.runsEnCours("pod-a")).isEmpty();
        assertThat(m.instancesAvecRunsEnCours()).doesNotContain("pod-a");
    }

    @Test
    void retirerDeLIndexRetireUnMembrePerime() {
        MagasinExecutions m = magasin();
        Prise x = enCours(m, JobType.SHELL);
        // le run reste RUNNING : en mémoire l'index se déduit de l'état, le retrait n'a d'effet que sur un membre stocké
        m.terminer(x.productionId(), x.runId(), 1, RunStatus.DONE_OK, 0, null, T0);
        m.retirerDeLIndex("pod-a", new MagasinExecutions.RefRun(x.productionId(), x.runId()));
        assertThat(m.runsEnCours("pod-a")).isEmpty();
    }

    @Test
    void verrouExclusifEtRenduSeulementParSonDetenteur() {
        MagasinExecutions m = magasin();
        assertThat(m.prendreVerrou("balayage", "a", 5000)).isTrue();
        assertThat(m.prendreVerrou("balayage", "b", 5000)).isFalse();
        assertThat(m.prendreVerrou("balayage", "a", 5000)).isTrue(); // déjà détenu : prolongé
        m.rendreVerrou("balayage", "b"); // pas le détenteur : sans effet
        assertThat(m.prendreVerrou("balayage", "b", 5000)).isFalse();
        m.rendreVerrou("balayage", "a");
        assertThat(m.prendreVerrou("balayage", "b", 5000)).isTrue();
    }

    @Test
    void verrouExpireApresSonTtl() throws Exception {
        MagasinExecutions m = magasin();
        assertThat(m.prendreVerrou("court", "a", 200)).isTrue();
        Thread.sleep(400);
        assertThat(m.prendreVerrou("court", "b", 200)).isTrue();
    }
}
