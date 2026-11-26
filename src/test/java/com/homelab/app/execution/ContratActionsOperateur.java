package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Contrat des actions d'opérateur (lot 12), rejoué pour chaque implémentation du magasin. */
public abstract class ContratActionsOperateur {

    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 50_000_000);
    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final Instant T1 = T0.plusSeconds(60);

    protected abstract MagasinExecutions magasin();

    /** Production PENDING de la chaîne, avec ses runs ; l'identifiant de la production est à lire dans {@code p[0]}. */
    private record Jeu(long p, long chaine, List<EtatRun> runs) {
        long r(int i) {
            return runs.get(i).id();
        }
    }

    private static EtatRun run(long p, long id, RunStatus statut, JobType type, boolean saute) {
        return new EtatRun(id, p, id, id + 1000, type, statut, 0, null, statut == RunStatus.WAITING ? null : T0, null,
                statut == RunStatus.DONE_KO ? 1 : null, null, saute, null);
    }

    private Jeu jeu(MagasinExecutions m, ProductionStatus statut, Object... specs) {
        long p = IDS.addAndGet(100);
        long chaine = p;
        List<EtatRun> runs = new ArrayList<>();
        long id = p;
        for (int i = 0; i < specs.length; i += 2) {
            RunStatus st = (RunStatus) specs[i];
            Object s = specs[i + 1];
            JobType type = s instanceof JobType t ? t : JobType.SHELL;
            boolean saute = Boolean.TRUE.equals(s);
            runs.add(run(p, ++id, st, type, saute));
        }
        m.creerProduction(new EtatProduction(p, chaine, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 3, null), runs);
        if (statut == ProductionStatus.DONE_KO || statut == ProductionStatus.DONE_OK) {
            assertThat(m.cloturer(p, statut, T0)).isTrue();
        }
        return new Jeu(p, chaine, runs);
    }

    private void demarrer(MagasinExecutions m, Jeu j, int i) {
        JobType type = j.runs.get(i).type();
        assertThat(m.preparer(j.p, j.r(i), 0, T0)).isTrue();
        List<Prise> prises = m.prendre(type, 10, 10, 0, "inst", T0);
        assertThat(prises).extracting(Prise::runId).contains(j.r(i));
        Prise prise = prises.stream().filter(x -> x.runId() == j.r(i)).findFirst().orElseThrow();
        assertThat(m.demarrer(j.p, j.r(i), prise.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
    }

    private static boolean aEvaluer(MagasinExecutions m, long p) {
        return m.aEvaluer(T1.plusSeconds(3600), 10_000).contains(p);
    }

    private static void viderAEvaluer(MagasinExecutions m, long p) {
        m.evaluee(p);
        assertThat(aEvaluer(m, p)).isFalse();
    }

    @Test
    void maintenirRetireDeLaFilePuisLibererReinscrit() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL, RunStatus.WAITING, JobType.SHELL);
        assertThat(m.preparer(j.p, j.r(0), 0, T0)).isTrue();
        assertThat(m.enFile(JobType.SHELL)).contains(j.r(0));

        ResultatAction maintenu = m.agirSurRun(j.p, j.r(0), ActionRun.MAINTENIR, null, null, T1);

        assertThat(maintenu.code()).isEqualTo(ResultatAction.Code.FAITE);
        assertThat(maintenu.avantRun()).isEqualTo(RunStatus.PENDING);
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.HELD);
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(j.r(0));
        assertThat(m.prendre(JobType.SHELL, 10, 10, 0, "inst", T1)).extracting(Prise::runId).doesNotContain(j.r(0));
        // un run HELD ne se maintient pas deux fois
        ResultatAction deux = m.agirSurRun(j.p, j.r(0), ActionRun.MAINTENIR, null, null, T1);
        assertThat(deux.code()).isEqualTo(ResultatAction.Code.STATUT_REFUSE);
        assertThat(deux.avantRun()).isEqualTo(RunStatus.HELD);

        viderAEvaluer(m, j.p);
        ResultatAction libere = m.agirSurRun(j.p, j.r(0), ActionRun.LIBERER, null, null, T1);
        assertThat(libere.faite()).isTrue();
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(aEvaluer(m, j.p)).as("la production est réévaluée").isTrue();
        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.LIBERER, null, null, T1).code())
                .isEqualTo(ResultatAction.Code.STATUT_REFUSE);
    }

    @Test
    void maintenirAnnuleLeRetryPlanifie() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL);
        demarrer(m, j, 0);
        assertThat(m.planifierRetry(j.p, j.r(0), 1, 1, "KO", T0, T1)).isEqualTo(ResultatTransition.FAITE);

        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.MAINTENIR, null, null, T0).faite()).isTrue();

        assertThat(m.relancerRetries(T1.plusSeconds(10), 10)).as("l'échéance de retry est annulée").isZero();
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(j.r(0));
    }

    @Test
    void sauterMarqueLeRunEtReinscritLaProduction() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL, RunStatus.WAITING, JobType.SHELL);
        viderAEvaluer(m, j.p);

        ResultatAction res = m.agirSurRun(j.p, j.r(0), ActionRun.SAUTER, null, "sauté par alice", T1);

        assertThat(res.faite()).isTrue();
        EtatRun r = m.run(j.p, j.r(0)).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(r.sauteParOperateur()).isTrue();
        assertThat(r.fin()).isEqualTo(T1);
        assertThat(r.details()).isEqualTo("sauté par alice");
        assertThat(aEvaluer(m, j.p)).isTrue();
        assertThat(m.evenements("0", 1000)).anySatisfy(e -> {
            assertThat(e.runId()).isEqualTo(j.r(0));
            assertThat(e.statut()).isEqualTo(RunStatus.SKIPPED);
        });
        // une trace s'ajoute aux détails existants, jamais ne les remplace
        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.SAUTER, null, "encore", T1).code())
                .isEqualTo(ResultatAction.Code.STATUT_REFUSE);
    }

    @Test
    void sauterUnRunPrisNonDemarreRendLaPlaceK8s() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.K8S_JOB);
        assertThat(m.preparer(j.p, j.r(0), 0, T0)).isTrue();
        List<Prise> prises = m.prendre(JobType.K8S_JOB, 10, 10, 0, "inst", T0);
        assertThat(prises).hasSize(1);
        assertThat(m.k8sEnCours()).isEqualTo(1);

        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.SAUTER, null, "saut", T1).faite()).isTrue();

        assertThat(m.k8sEnCours()).as("la place prise est rendue").isZero();
        assertThat(m.demarrer(j.p, j.r(0), prises.get(0).jeton(), T1).issue()).isEqualTo(ResultatDemarrage.Issue.PERDU);
        assertThat(m.reprendrePrisesPerimees(T1.plusSeconds(3600), 1000, 100)).isZero();
        assertThat(m.k8sEnCours()).isZero();
    }

    @Test
    void arreterUnRunEnCoursLeSortDuCircuit() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.K8S_JOB);
        demarrer(m, j, 0);
        assertThat(m.productionDuRun(j.r(0))).isPresent();
        assertThat(m.k8sEnCours()).isEqualTo(1);
        viderAEvaluer(m, j.p);

        ResultatAction res = m.agirSurRun(j.p, j.r(0), ActionRun.ARRETER, null, "ABORTED par opérateur", T1);

        assertThat(res.faite()).isTrue();
        assertThat(res.avantRun()).isEqualTo(RunStatus.RUNNING);
        EtatRun r = m.run(j.p, j.r(0)).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.ABORTED);
        assertThat(r.fin()).isEqualTo(T1);
        assertThat(m.productionDuRun(j.r(0))).isEmpty();
        assertThat(m.k8sEnCours()).isZero();
        assertThat(aEvaluer(m, j.p)).isTrue();
        // la fin tardive de l'exécuteur est ignorée
        assertThat(m.terminer(j.p, j.r(0), 1, RunStatus.DONE_OK, 0, null, T1)).isEqualTo(ResultatTransition.PERDUE);
        // un run terminé ne s'arrête plus
        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.ARRETER, null, null, T1).code())
                .isEqualTo(ResultatAction.Code.STATUT_REFUSE);
    }

    @Test
    void actionSurRunOuProductionInconnus() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL);
        assertThat(m.agirSurRun(j.p, j.r(0) + 99_999, ActionRun.MAINTENIR, null, null, T0).code())
                .isEqualTo(ResultatAction.Code.ABSENTE);
        assertThat(m.agirSurRun(j.p + 99_999, j.r(0), ActionRun.MAINTENIR, null, null, T0).code())
                .isEqualTo(ResultatAction.Code.ABSENTE);
        assertThat(m.agirSurProduction(j.p + 99_999, ActionProduction.REPRENDRE, null, T0, 0, List.of()).code())
                .isEqualTo(ResultatAction.Code.ABSENTE);
    }

    @Test
    void forcerOkRouvreLaProductionEtRemetLesSautesDePropagation() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_KO, JobType.SHELL, RunStatus.SKIPPED, JobType.SHELL,
                RunStatus.SKIPPED, true);
        assertThat(m.nombreProductionsActives(j.chaine)).isZero();

        ResultatAction res = m.agirSurRun(j.p, j.r(0), ActionRun.FORCER_OK, null, "forcé par alice", T1);

        assertThat(res.faite()).isTrue();
        assertThat(res.avantRun()).isEqualTo(RunStatus.DONE_KO);
        assertThat(res.statutProduction()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(res.touches()).isEqualTo(1);
        EtatRun forc = m.run(j.p, j.r(0)).orElseThrow();
        assertThat(forc.statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(forc.details()).isEqualTo("forcé par alice");
        assertThat(m.estForce(j.p, j.r(0))).isTrue();
        assertThat(m.run(j.p, j.r(1)).orElseThrow().statut()).as("aval de propagation réévalué").isEqualTo(RunStatus.WAITING);
        assertThat(m.run(j.p, j.r(2)).orElseThrow().statut()).as("saut opérateur conservé").isEqualTo(RunStatus.SKIPPED);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m.nombreProductionsActives(j.chaine)).isPositive();
        assertThat(aEvaluer(m, j.p)).isTrue();
        assertThat(m.epoch(j.p)).as("réouverture d'une production close").isEqualTo(1);

        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.FORCER_OK, null, "bis", T1).code())
                .isEqualTo(ResultatAction.Code.STATUT_REFUSE);
        assertThat(m.agirSurRun(j.p, j.r(1), ActionRun.FORCER_OK, null, "ter", T1).avantRun()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void forcerOkSurUnRunAbortedEtProductionEnCoursNeLaRouvrePas() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.ABORTED, JobType.SHELL, RunStatus.SKIPPED, JobType.SHELL,
                RunStatus.RUNNING, JobType.SHELL);

        ResultatAction res = m.agirSurRun(j.p, j.r(0), ActionRun.FORCER_OK, null, "forcé", T1);

        assertThat(res.faite()).isTrue();
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(m.run(j.p, j.r(0)).orElseThrow().fin()).as("fin conservée si déjà posée").isEqualTo(T0);
        assertThat(m.run(j.p, j.r(1)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.PENDING);
        assertThat(m.epoch(j.p)).isZero();
    }

    @Test
    void definirUnStatutEcritDirectementLeRun() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL, RunStatus.WAITING, JobType.SHELL,
                RunStatus.WAITING, JobType.SHELL);

        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.DEFINIR, RunStatus.DONE_OK, "Statut forcé à DONE_OK par bob", T1).faite())
                .isTrue();
        EtatRun ok = m.run(j.p, j.r(0)).orElseThrow();
        assertThat(ok.statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(ok.code()).isZero();
        assertThat(ok.fin()).isEqualTo(T1);
        assertThat(ok.debut()).as("début posé à défaut").isEqualTo(T1);

        assertThat(m.agirSurRun(j.p, j.r(1), ActionRun.DEFINIR, RunStatus.DONE_KO, "ko", T1).faite()).isTrue();
        assertThat(m.run(j.p, j.r(1)).orElseThrow().code()).isEqualTo(1);

        assertThat(m.agirSurRun(j.p, j.r(2), ActionRun.DEFINIR, RunStatus.RUNNING, "run", T1).faite()).isTrue();
        EtatRun en = m.run(j.p, j.r(2)).orElseThrow();
        assertThat(en.statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(en.tentative()).isEqualTo(1);
        assertThat(en.debut()).isEqualTo(T1);
        assertThat(m.productionDuRun(j.r(2))).hasValue(j.p);

        // même statut : sans effet
        ResultatAction idem = m.agirSurRun(j.p, j.r(2), ActionRun.DEFINIR, RunStatus.RUNNING, "idem", T1);
        assertThat(idem.faite()).isTrue();
        assertThat(idem.touches()).isZero();
        assertThat(m.run(j.p, j.r(2)).orElseThrow().tentative()).isEqualTo(1);

        // RUNNING -> WAITING : remis comme neuf, sorti du circuit
        assertThat(m.agirSurRun(j.p, j.r(2), ActionRun.DEFINIR, RunStatus.WAITING, "retour", T1).faite()).isTrue();
        EtatRun neuf = m.run(j.p, j.r(2)).orElseThrow();
        assertThat(neuf.statut()).isEqualTo(RunStatus.WAITING);
        assertThat(neuf.tentative()).isZero();
        assertThat(neuf.debut()).isNull();
        assertThat(m.productionDuRun(j.r(2))).isEmpty();
    }

    @Test
    void definirWaitingSurUneProductionCloseLaRouvre() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_OK, RunStatus.DONE_OK, JobType.SHELL);

        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.DEFINIR, RunStatus.WAITING, "t", T1).faite()).isTrue();

        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(aEvaluer(m, j.p)).isTrue();
        assertThat(m.epoch(j.p)).isEqualTo(1);
    }

    @Test
    void definirOkSurUnKoRouvreUneProductionDoneKoSeulement() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_KO, JobType.SHELL);
        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.DEFINIR, RunStatus.DONE_OK, "t", T1).faite()).isTrue();
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void reprendreRefuseSelonLEtat() {
        MagasinExecutions m = magasin();
        Jeu enCours = jeu(m, ProductionStatus.PENDING, RunStatus.DONE_KO, JobType.SHELL, RunStatus.RUNNING, JobType.SHELL);
        assertThat(m.agirSurProduction(enCours.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of()).code())
                .isEqualTo(ResultatAction.Code.RUN_EN_COURS);

        Jeu active = jeu(m, ProductionStatus.PENDING, RunStatus.DONE_KO, JobType.SHELL);
        ResultatAction pasClose = m.agirSurProduction(active.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of());
        assertThat(pasClose.code()).isEqualTo(ResultatAction.Code.PRODUCTION_REFUSEE);
        assertThat(pasClose.statutProduction()).isEqualTo(ProductionStatus.PENDING);

        Jeu ok = jeu(m, ProductionStatus.DONE_OK, RunStatus.DONE_OK, JobType.SHELL);
        ResultatAction dejaOk = m.agirSurProduction(ok.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of());
        assertThat(dejaOk.code()).isEqualTo(ResultatAction.Code.PRODUCTION_REFUSEE);
        assertThat(dejaOk.statutProduction()).isEqualTo(ProductionStatus.DONE_OK);

        Jeu rien = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_OK, JobType.SHELL);
        assertThat(m.agirSurProduction(rien.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of()).code())
                .isEqualTo(ResultatAction.Code.RIEN_A_REPRENDRE);
        assertThat(m.production(rien.p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void reprendreRemetLesEchecsEtConserveLesReussitesEtLesSauts() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_OK, JobType.SHELL, RunStatus.DONE_KO, JobType.SHELL,
                RunStatus.SKIPPED, JobType.SHELL, RunStatus.SKIPPED, true, RunStatus.ABORTED, JobType.SHELL);
        viderAEvaluer(m, j.p);

        ResultatAction res = m.agirSurProduction(j.p, ActionProduction.REPRENDRE, "reprise", T1, 0, List.of());

        assertThat(res.faite()).isTrue();
        assertThat(res.touches()).isEqualTo(3);
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        for (int i : new int[]{1, 2, 4}) {
            EtatRun r = m.run(j.p, j.r(i)).orElseThrow();
            assertThat(r.statut()).as("run " + i).isEqualTo(RunStatus.WAITING);
            assertThat(r.tentative()).isZero();
            assertThat(r.code()).isNull();
            assertThat(r.fin()).isNull();
        }
        assertThat(m.run(j.p, j.r(3)).orElseThrow().statut()).as("saut opérateur conservé").isEqualTo(RunStatus.SKIPPED);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m.nombreProductionsActives(j.chaine)).isPositive();
        assertThat(aEvaluer(m, j.p)).isTrue();
        assertThat(m.epoch(j.p)).isEqualTo(1);
    }

    @Test
    void reprendreConserveLeMarquageForce() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_KO, JobType.SHELL, RunStatus.DONE_KO, JobType.SHELL);
        assertThat(m.agirSurRun(j.p, j.r(0), ActionRun.FORCER_OK, null, "f", T1).faite()).isTrue();
        // production rouverte RUNNING avec un run encore KO : on la referme pour reprendre
        assertThat(m.agirSurRun(j.p, j.r(1), ActionRun.DEFINIR, RunStatus.DONE_KO, "k", T1).faite()).isTrue();
        assertThat(m.cloturer(j.p, ProductionStatus.DONE_KO, T1)).isTrue();

        assertThat(m.agirSurProduction(j.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of()).faite()).isTrue();

        assertThat(m.estForce(j.p, j.r(0))).isTrue();
        assertThat(m.estForce(j.p, j.r(1))).isFalse();
    }

    @Test
    void reprendreEffaceLaMiseEnErreurEtReevalueLesJobsErreurApplication() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.DONE_OK, JobType.ERREUR_APPLICATION, RunStatus.SKIPPED, JobType.SHELL);
        assertThat(m.marquerEnErreur(j.p, "boum")).isTrue();
        assertThat(m.run(j.p, j.r(1)).orElseThrow().statut()).isEqualTo(RunStatus.SKIPPED);
        // le SKIPPED de propagation ne peut pas être « cloturé » avec la production : on referme la production en KO
        assertThat(m.cloturer(j.p, ProductionStatus.DONE_KO, T0)).isTrue();

        ResultatAction res = m.agirSurProduction(j.p, ActionProduction.REPRENDRE, "reprise", T1, 0, List.of());

        assertThat(res.faite()).isTrue();
        assertThat(m.enErreur(j.p)).isFalse();
        assertThat(m.messageErreur(j.p)).isEmpty();
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.run(j.p, j.r(1)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void relancerToutRemetTousLesRunsAZeroEtCreeLesNouveaux() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.DONE_KO, RunStatus.DONE_OK, JobType.SHELL, RunStatus.SKIPPED, true,
                RunStatus.DONE_KO, JobType.SHELL);
        assertThat(m.marquerEnErreur(j.p, "boum")).isTrue();
        long nouveau = j.r(2) + 1;
        EtatRun ajoute = new EtatRun(nouveau, j.p, nouveau, nouveau + 1000, JobType.SHELL, RunStatus.WAITING, 0, null, null,
                null, null, null, false, null);

        ResultatAction res = m.agirSurProduction(j.p, ActionProduction.RELANCER, "relance", T1, 7, List.of(ajoute));

        assertThat(res.faite()).isTrue();
        assertThat(res.touches()).isEqualTo(4);
        for (int i = 0; i < 3; i++) {
            EtatRun r = m.run(j.p, j.r(i)).orElseThrow();
            assertThat(r.statut()).isEqualTo(RunStatus.WAITING);
            assertThat(r.sauteParOperateur()).isFalse();
            assertThat(r.tentative()).isZero();
            assertThat(r.fin()).isNull();
        }
        assertThat(m.run(j.p, nouveau).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        EtatProduction p = m.production(j.p).orElseThrow();
        assertThat(p.statut()).isEqualTo(ProductionStatus.PENDING);
        assertThat(p.versionChaine()).isEqualTo(7);
        assertThat(m.enErreur(j.p)).as("la mise en erreur n'est pas effacée").isTrue();
        assertThat(m.nombreProductionsActives(j.chaine)).isPositive();
        assertThat(aEvaluer(m, j.p)).isTrue();
        assertThat(m.epoch(j.p)).isEqualTo(1);
    }

    @Test
    void relancerToutSortDuCircuitLesRunsEnCours() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.K8S_JOB);
        demarrer(m, j, 0);
        assertThat(m.k8sEnCours()).isEqualTo(1);

        assertThat(m.agirSurProduction(j.p, ActionProduction.RELANCER, "r", T1, 0, List.of()).faite()).isTrue();

        assertThat(m.k8sEnCours()).isZero();
        assertThat(m.productionDuRun(j.r(0))).isEmpty();
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.PENDING);
        assertThat(m.epoch(j.p)).as("production non close : pas de réouverture").isZero();
    }

    @Test
    void arreterUneProductionAbortTousLesRunsActifs() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.DONE_OK, JobType.SHELL, RunStatus.WAITING, JobType.SHELL,
                RunStatus.HELD, JobType.SHELL, RunStatus.RUNNING, JobType.SHELL, RunStatus.WAITING, JobType.SHELL);
        assertThat(m.preparer(j.p, j.r(4), 0, T0)).isTrue();

        ResultatAction res = m.agirSurProduction(j.p, ActionProduction.ARRETER, "ABORTED par opérateur", T1, 0, List.of());

        assertThat(res.faite()).isTrue();
        assertThat(res.touches()).isEqualTo(4);
        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        for (int i = 1; i < 5; i++) {
            EtatRun r = m.run(j.p, j.r(i)).orElseThrow();
            assertThat(r.statut()).isEqualTo(RunStatus.ABORTED);
            assertThat(r.fin()).isEqualTo(T1);
            assertThat(r.details()).isEqualTo("ABORTED par opérateur");
        }
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.ABORTED);
        assertThat(m.nombreProductionsActives(j.chaine)).isZero();
        assertThat(aEvaluer(m, j.p)).isFalse();
        assertThat(m.aArchiver()).contains(j.p);
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(j.r(4));
        // déjà close : refusée
        assertThat(m.agirSurProduction(j.p, ActionProduction.ARRETER, "bis", T1, 0, List.of()).code())
                .isEqualTo(ResultatAction.Code.PRODUCTION_REFUSEE);
    }

    @Test
    void reprendreUneProductionAbortedEstPossible() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL);
        assertThat(m.agirSurProduction(j.p, ActionProduction.ARRETER, "stop", T1, 0, List.of()).faite()).isTrue();

        assertThat(m.agirSurProduction(j.p, ActionProduction.REPRENDRE, "r", T1, 0, List.of()).faite()).isTrue();

        assertThat(m.run(j.p, j.r(0)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.production(j.p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m.epoch(j.p)).isEqualTo(1);
    }

    @Test
    void localiserUnRunDeToutStatut() {
        MagasinExecutions m = magasin();
        Jeu actif = jeu(m, ProductionStatus.PENDING, RunStatus.WAITING, JobType.SHELL);
        Jeu close = jeu(m, ProductionStatus.DONE_OK, RunStatus.DONE_OK, JobType.SHELL);
        assertThat(m.localiserRun(actif.r(0))).hasValue(actif.p);
        assertThat(m.localiserRun(close.r(0))).hasValue(close.p);
        assertThat(m.localiserRun(close.r(0) + 99_999)).isEmpty();
    }

    @Test
    void rechargerUneProductionArchiveeEstIdempotenteEtReversible() {
        MagasinExecutions m = magasin();
        long p = IDS.addAndGet(100);
        EtatProduction prod = new EtatProduction(p, p, LocalDate.of(2026, 11, 22), 0, ProductionStatus.DONE_KO, 4, null);
        EtatRun ko = new EtatRun(p + 1, p, 1, 1001, JobType.SHELL, RunStatus.DONE_KO, 1, T0, T0, null, 1, null, false, "x");
        EtatRun ok = new EtatRun(p + 2, p, 2, 1002, JobType.SHELL, RunStatus.DONE_OK, 1, T0, T0, null, 0, null, false, null);
        ProductionArchivee archivee = new ProductionArchivee(prod, List.of(ko, ok), true, "boum", Set.of(p + 2));

        assertThat(m.recharger(archivee)).isTrue();
        assertThat(m.recharger(archivee)).as("déjà rechargée").isFalse();

        assertThat(m.production(p)).contains(prod);
        assertThat(m.runs(p)).hasSize(2);
        assertThat(m.enErreur(p)).isTrue();
        assertThat(m.messageErreur(p)).contains("boum");
        assertThat(m.estForce(p, p + 2)).isTrue();
        assertThat(m.estForce(p, p + 1)).isFalse();
        assertThat(m.epoch(p)).isEqualTo(1);
        assertThat(m.idProduction(p, LocalDate.of(2026, 11, 22), 0)).hasValue(p);
        assertThat(m.nombreProductionsActives(p)).as("production close : pas active").isZero();

        assertThat(m.retirerRechargee(p)).isTrue();
        assertThat(m.production(p)).isEmpty();
        assertThat(m.runs(p)).isEmpty();
        assertThat(m.idProduction(p, LocalDate.of(2026, 11, 22), 0)).isEmpty();
        assertThat(m.retirerRechargee(p)).isFalse();
    }

    @Test
    void uneProductionRechargeeEtRouverteNeSeRetirePas() {
        MagasinExecutions m = magasin();
        long p = IDS.addAndGet(100);
        EtatProduction prod = new EtatProduction(p, p, LocalDate.of(2026, 11, 21), 0, ProductionStatus.DONE_KO, 4, null);
        EtatRun ko = new EtatRun(p + 1, p, 1, 1001, JobType.SHELL, RunStatus.DONE_KO, 1, T0, T0, null, 1, null, false, null);
        assertThat(m.recharger(new ProductionArchivee(prod, List.of(ko), false, null, Set.of()))).isTrue();

        assertThat(m.agirSurRun(p, p + 1, ActionRun.FORCER_OK, null, "f", T1).faite()).isTrue();

        assertThat(m.epoch(p)).isEqualTo(2);
        assertThat(m.retirerRechargee(p)).isFalse();
        assertThat(m.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(m.nombreProductionsActives(p)).isPositive();
    }
}
