package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.MagasinAgents.Lancement;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.RefRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Contrat commun des magasins pour les runs d'agents : rejoué pour chaque implémentation (même objet que le magasin d'exécution). */
public abstract class ContratMagasinAgents {

    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 50_000_000);
    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");

    private MagasinAgents courant;

    /** Un magasin neuf, vide (même objet pour {@link MagasinAgents} et {@link MagasinExecutions}). */
    protected abstract MagasinAgents creer();

    @BeforeEach
    void nouveauMagasin() {
        courant = creer();
    }

    /** Le magasin du test en cours. */
    protected final MagasinAgents agents() {
        return courant;
    }

    /**
     * Identifiant d'une nouvelle production (et de sa chaîne), suivi de {@code n} identifiants de runs espacés de
     * {@link #pasIds()} : une façade à plusieurs shards les veut congrus.
     */
    protected long nouvelleProduction(int n) {
        long p = IDS.incrementAndGet();
        IDS.addAndGet((long) (n + 1) * pasIds());
        return p;
    }

    /** Faux pour une façade dont le flux d'événements n'est pas lisible d'un bloc (curseurs par shard, couverts ailleurs). */
    protected boolean fluxDisponible() {
        return true;
    }

    protected int pasIds() {
        return 1;
    }

    private MagasinExecutions m() {
        return (MagasinExecutions) agents();
    }

    /** Production à {@code n} runs AGENT prêts pour l'agent (PENDING, dans sa file) ; renvoie [production, run1, run2, ...]. */
    private long[] prets(long agentId, int n) {
        long p = nouvelleProduction(n);
        List<EtatRun> runs = new ArrayList<>();
        long[] ids = new long[n + 1];
        ids[0] = p;
        for (int i = 0; i < n; i++) {
            long r = p + (long) (i + 1) * pasIds();
            ids[i + 1] = r;
            runs.add(new EtatRun(r, p, 10 + i, 20 + i, JobType.AGENT, RunStatus.WAITING, 0, null, null, null, null, null,
                    false, null));
        }
        m().creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null), runs);
        for (int i = 1; i <= n; i++) {
            assertThat(agents().preparerPourAgent(p, ids[i], i, agentId, T)).isTrue();
        }
        return ids;
    }

    private static Remise remise(long p, long r) {
        return new Remise(p, r, UUID.randomUUID().toString());
    }

    @Test
    void preparerPourAgentMetLeRunDansSaFile() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 2);
        assertThat(m().run(ids[0], ids[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(agents().pretsPourAgent(agent, 10)).containsExactly(new RefRun(ids[0], ids[1]), new RefRun(ids[0], ids[2]));
        assertThat(agents().pretsPourAgent(agent + 1, 10)).isEmpty();
        assertThat(agents().enAttenteDeLAgent(agent)).isEqualTo(2);
        assertThat(agents().pretsPourAgent(agent, 1)).hasSize(1);
        // un run déjà préparé ne l'est pas deux fois
        assertThat(agents().preparerPourAgent(ids[0], ids[1], 1, agent, T)).isFalse();
    }

    @Test
    void retryEchuEstVentileVersLaFileDeSonAgent() {
        long agent = IDS.incrementAndGet();
        long autre = IDS.incrementAndGet();
        long[] mien = prets(agent, 1);
        long[] sien = prets(autre, 1);
        List<Remise> demandes = List.of(remise(mien[0], mien[1]));
        assertThat(agents().remettreAgentLot(agent, 5, demandes, T)).hasSize(1);
        // échec avec nouvel essai : le run repasse PENDING avec une échéance, hors de toute file
        assertThat(m().planifierRetry(mien[0], mien[1], 1, 1, "ko", T, T.plusSeconds(60))).isEqualTo(ResultatTransition.FAITE);
        assertThat(agents().pretsPourAgent(agent, 10)).isEmpty();
        assertThat(m().relancerRetries(T.plusSeconds(61), 10)).isEqualTo(1);
        // la file commune des runs AGENT est ventilée : seul le bon agent le voit
        assertThat(agents().pretsPourAgent(autre, 10)).containsExactly(new RefRun(sien[0], sien[1]));
        assertThat(agents().pretsPourAgent(agent, 10)).containsExactly(new RefRun(mien[0], mien[1]));
    }

    @Test
    void remettreAgentPoseLeLancementEtPasseRunning() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 1);
        Remise r = remise(ids[0], ids[1]);
        assertThat(agents().remettreAgentLot(agent, 5, List.of(r), T)).containsExactly(new RefRun(ids[0], ids[1]));
        EtatRun etat = m().run(ids[0], ids[1]).orElseThrow();
        assertThat(etat.statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(etat.tentative()).isEqualTo(1);
        assertThat(etat.debut()).isEqualTo(T);
        assertThat(m().production(ids[0]).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m().productionDuRun(ids[1])).hasValue(ids[0]);
        Lancement l = agents().lancement(ids[0], ids[1]).orElseThrow();
        assertThat(l.lancementId()).isEqualTo(r.lancementId());
        assertThat(l.agentId()).isEqualTo(agent);
        assertThat(l.remisLe()).isEqualTo(T);
        assertThat(l.recuLe()).isNull();
        assertThat(agents().runDuLancement(r.lancementId())).contains(new RefRun(ids[0], ids[1]));
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(1);
        assertThat(agents().pretsPourAgent(agent, 10)).isEmpty();
        if (fluxDisponible()) {
            assertThat(m().evenements("0", 1000)).anyMatch(e -> e.runId() == ids[1] && e.statut() == RunStatus.RUNNING);
        }
    }

    @Test
    void remettreAgentRespecteRunsMax() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 4);
        List<Remise> demandes = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            demandes.add(remise(ids[0], ids[i]));
        }
        assertThat(agents().remettreAgentLot(agent, 3, demandes, T)).hasSize(3);
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(3);
        // plus de place : rien de plus, le quatrième reste prêt
        assertThat(agents().remettreAgentLot(agent, 3, List.of(demandes.get(3)), T)).isEmpty();
        assertThat(agents().pretsPourAgent(agent, 10)).containsExactly(new RefRun(ids[0], ids[4]));
        // une place libérée par une fin : il est remis
        m().terminer(ids[0], ids[1], 1, RunStatus.DONE_OK, 0, "ok", T);
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(2);
        assertThat(agents().remettreAgentLot(agent, 3, List.of(demandes.get(3)), T)).hasSize(1);
    }

    @Test
    void deuxRemisesConcurrentesNEnvoientQuUnLancement() throws Exception {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 1);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch depart = new CountDownLatch(1);
        List<Future<List<RefRun>>> res = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            res.add(pool.submit(() -> {
                depart.await();
                return agents().remettreAgentLot(agent, 5, List.of(remise(ids[0], ids[1])), T);
            }));
        }
        depart.countDown();
        int pris = 0;
        for (Future<List<RefRun>> f : res) {
            pris += f.get().size();
        }
        pool.shutdown();
        assertThat(pris).isEqualTo(1);
        assertThat(m().run(ids[0], ids[1]).orElseThrow().tentative()).isEqualTo(1);
    }

    @Test
    void remettreAgentIgnoreUnRunQuiNEstPlusPending() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 2);
        m().transition(ids[0], ids[1], RunStatus.PENDING, RunStatus.ABORTED, Map.of());
        List<RefRun> pris = agents().remettreAgentLot(agent, 5, List.of(remise(ids[0], ids[1]), remise(ids[0], ids[2])), T);
        assertThat(pris).containsExactly(new RefRun(ids[0], ids[2]));
        assertThat(m().run(ids[0], ids[1]).orElseThrow().statut()).isEqualTo(RunStatus.ABORTED);
        assertThat(agents().lancement(ids[0], ids[1])).isEmpty();
    }

    @Test
    void remettreAgentRefuseUnRunPretPourUnAutreAgent() {
        long agent = IDS.incrementAndGet();
        long autre = IDS.incrementAndGet();
        long[] ids = prets(autre, 1);
        assertThat(agents().remettreAgentLot(agent, 5, List.of(remise(ids[0], ids[1])), T)).isEmpty();
        assertThat(m().run(ids[0], ids[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void enCoursNeCompteQueLesRunsRunningDeLAgent() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 2);
        agents().remettreAgentLot(agent, 5, List.of(remise(ids[0], ids[1]), remise(ids[0], ids[2])), T);
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(2);
        m().terminer(ids[0], ids[1], 1, RunStatus.DONE_KO, 3, "ko", T);
        m().transition(ids[0], ids[2], RunStatus.RUNNING, RunStatus.ABORTED, Map.of());
        assertThat(agents().enCoursDeLAgent(agent)).isZero();
        // le lancement reste lisible après la fin (FINI rejoué, ARRETER perdu)
        assertThat(agents().lancement(ids[0], ids[2])).isPresent();
    }

    @Test
    void recuNEstPoseQuUneFoisEtParLAgentDuLancement() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 1);
        Remise r = remise(ids[0], ids[1]);
        agents().remettreAgentLot(agent, 5, List.of(r), T);
        assertThat(agents().marquerRecu(agent + 1, r.lancementId(), T.plusSeconds(1))).isFalse();
        assertThat(agents().marquerRecu(agent, UUID.randomUUID().toString(), T.plusSeconds(1))).isFalse();
        assertThat(agents().marquerRecu(agent, r.lancementId(), T.plusSeconds(1))).isTrue();
        assertThat(agents().marquerRecu(agent, r.lancementId(), T.plusSeconds(2))).isFalse();
        assertThat(agents().lancement(ids[0], ids[1]).orElseThrow().recuLe()).isEqualTo(T.plusSeconds(1));
    }

    @Test
    void renvoiUneSeuleFoisParFenetre() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 2);
        Remise sansRecu = remise(ids[0], ids[1]);
        Remise recu = remise(ids[0], ids[2]);
        agents().remettreAgentLot(agent, 5, List.of(sansRecu, recu), T);
        agents().marquerRecu(agent, recu.lancementId(), T.plusSeconds(1));
        Instant avant = T.plusSeconds(60);
        assertThat(agents().remisSansRecu(agent, T)).isEmpty(); // remis à T, pas avant T
        assertThat(agents().remisSansRecu(agent, avant)).containsExactly(new RefRun(ids[0], ids[1]));
        assertThat(agents().marquerRenvoi(recu.lancementId(), avant, avant)).isFalse(); // accusé : jamais renvoyé
        assertThat(agents().marquerRenvoi(sansRecu.lancementId(), avant, avant)).isTrue();
        assertThat(agents().marquerRenvoi(sansRecu.lancementId(), avant, avant)).isFalse(); // déjà renvoyé dans la fenêtre
        assertThat(agents().remisSansRecu(agent, avant)).isEmpty();
        assertThat(agents().remisSansRecu(agent, avant.plusSeconds(61))).containsExactly(new RefRun(ids[0], ids[1]));
    }

    @Test
    void demarrageAgentPoseDebutEtSortieSiRunningSousCeLancement() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 1);
        Remise r = remise(ids[0], ids[1]);
        agents().remettreAgentLot(agent, 5, List.of(r), T);
        assertThat(agents().demarrageAgent(UUID.randomUUID().toString(), T.plusSeconds(2), "pid:1")).isFalse();
        assertThat(agents().demarrageAgent(r.lancementId(), T.plusSeconds(2), "pid:4242")).isTrue();
        assertThat(m().run(ids[0], ids[1]).orElseThrow().debut()).isEqualTo(T.plusSeconds(2));
        assertThat(agents().demarrageAgent(r.lancementId(), T.plusSeconds(3), null)).isTrue(); // sortie inchangée
        m().terminer(ids[0], ids[1], 1, RunStatus.DONE_OK, 0, "ok", T);
        assertThat(agents().demarrageAgent(r.lancementId(), T.plusSeconds(4), "pid:1")).isFalse();
    }

    @Test
    void uneNouvelleRemiseApresRetryRemplaceLeLancement() {
        long agent = IDS.incrementAndGet();
        long[] ids = prets(agent, 1);
        Remise premier = remise(ids[0], ids[1]);
        agents().remettreAgentLot(agent, 5, List.of(premier), T);
        m().planifierRetry(ids[0], ids[1], 1, 1, "ko", T, T.plusSeconds(1));
        m().relancerRetries(T.plusSeconds(2), 10);
        Remise second = remise(ids[0], ids[1]);
        assertThat(agents().remettreAgentLot(agent, 5, List.of(second), T.plusSeconds(2))).hasSize(1);
        assertThat(m().run(ids[0], ids[1]).orElseThrow().tentative()).isEqualTo(2);
        assertThat(agents().lancement(ids[0], ids[1]).orElseThrow().lancementId()).isEqualTo(second.lancementId());
        assertThat(agents().lancement(ids[0], ids[1]).orElseThrow().recuLe()).isNull();
        // l'ancien lancement ne désigne plus un run RUNNING sous lui : plus de DEMARRE ni de RECU possibles
        assertThat(agents().demarrageAgent(premier.lancementId(), T, "pid:1")).isFalse();
        assertThat(agents().marquerRecu(agent, premier.lancementId(), T)).isFalse();
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(1);
    }

    /** Aucune réplique n'acquitte : tout le lot revient PENDING dans la file de l'agent et rien n'est remis. */
    protected void verifierNonAcquittementAgent(MagasinAgents magasin) {
        MagasinExecutions mx = (MagasinExecutions) magasin;
        long agent = IDS.incrementAndGet();
        long p = nouvelleProduction(2);
        long r1 = p + pasIds();
        long r2 = p + 2L * pasIds();
        mx.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r1, p, 1, 2, JobType.AGENT, RunStatus.WAITING, 0, null, null, null, null, null, false, null),
                        new EtatRun(r2, p, 2, 3, JobType.AGENT, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.preparerPourAgent(p, r1, 1, agent, T);
        magasin.preparerPourAgent(p, r2, 2, agent, T);
        Remise a = remise(p, r1);
        assertThat(magasin.remettreAgentLot(agent, 5, List.of(a, remise(p, r2)), T)).isEmpty();
        for (long r : new long[]{r1, r2}) {
            EtatRun etat = mx.run(p, r).orElseThrow();
            assertThat(etat.statut()).isEqualTo(RunStatus.PENDING);
            assertThat(etat.tentative()).isZero();
            assertThat(magasin.lancement(p, r)).isEmpty();
        }
        assertThat(mx.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING); // inchangé : seul le run est annulé
        assertThat(magasin.enCoursDeLAgent(agent)).isZero();
        assertThat(magasin.runDuLancement(a.lancementId())).isEmpty();
        assertThat(magasin.pretsPourAgent(agent, 10)).containsExactly(new RefRun(p, r1), new RefRun(p, r2));
    }
}
