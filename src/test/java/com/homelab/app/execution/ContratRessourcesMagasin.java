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
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Contrat des ressources MUTEX et QUOTA du magasin d'exécution : rejoué pour chaque implémentation (lot 8, #222). */
public abstract class ContratRessourcesMagasin {

    protected static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 50_000_000);

    protected abstract MagasinExecutions magasin();

    /** Production de {@code n} runs WAITING ; renvoie les ids des runs (id de production = {@code productionId}). */
    protected record Jeu(long productionId, List<Long> runs) {
        long run(int i) {
            return runs.get(i);
        }
    }

    protected Jeu jeu(MagasinExecutions m, int n) {
        long p = IDS.incrementAndGet();
        long premier = IDS.addAndGet(10);
        List<EtatRun> liste = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            liste.add(new EtatRun(premier + i, p, 10 + i, 20 + i, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null,
                    null, false, null));
        }
        m.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 3, null), liste);
        return new Jeu(p, liste.stream().map(EtatRun::id).toList());
    }

    protected static long nouvelleRessource() {
        return IDS.incrementAndGet();
    }

    protected static BesoinRessource besoin(long ressource, int quantite, int capacite) {
        return new BesoinRessource(ressource, "res-" + ressource, quantite, capacite, 3600);
    }

    protected ResultatReservation reserver(MagasinExecutions m, Jeu j, int i, BesoinRessource... besoins) {
        return m.reserverRessources(j.productionId(), j.run(i), List.of(besoins), T0);
    }

    @Test
    void mutexUnSeulALaFois() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 2);
        long r = nouvelleRessource();

        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).reservee()).isTrue();
        ResultatReservation refus = reserver(m, j, 1, besoin(r, 1, 1));

        assertThat(refus.etat()).isEqualTo(ResultatReservation.Etat.REFUSEE);
        assertThat(refus.ressourceId()).isEqualTo(r);
        assertThat(refus.utilise()).isEqualTo(1);
        assertThat(refus.capacite()).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
    }

    @Test
    void quotaRespecte() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 4);
        long r = nouvelleRessource();
        for (int i = 0; i < 3; i++) {
            assertThat(reserver(m, j, i, besoin(r, 1, 3)).reservee()).isTrue();
        }
        assertThat(reserver(m, j, 3, besoin(r, 1, 3)).etat()).isEqualTo(ResultatReservation.Etat.REFUSEE);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(3);
    }

    @Test
    void uneQuantiteSuperieureAuResteEstRefusee() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 2);
        long r = nouvelleRessource();
        assertThat(reserver(m, j, 0, besoin(r, 2, 3)).reservee()).isTrue();
        ResultatReservation refus = reserver(m, j, 1, besoin(r, 2, 3));
        assertThat(refus.etat()).isEqualTo(ResultatReservation.Etat.REFUSEE);
        assertThat(refus.utilise()).isEqualTo(2);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(2);
    }

    @Test
    void reservationToutOuRienRienPrisSurLaRessourceLibre() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 2);
        long libre = nouvelleRessource();
        long prise = libre + 1;
        assertThat(reserver(m, j, 0, besoin(prise, 1, 1)).reservee()).isTrue();

        ResultatReservation refus = reserver(m, j, 1, besoin(libre, 1, 1), besoin(prise, 1, 1));

        assertThat(refus.etat()).isEqualTo(ResultatReservation.Etat.REFUSEE);
        assertThat(refus.ressourceId()).isEqualTo(prise);
        assertThat(m.ressourceUtilisee(libre)).as("rien n'est pris sur la ressource libre").isZero();
    }

    @Test
    void reservationIdempotente() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        assertThat(reserver(m, j, 0, besoin(r, 2, 2)).reservee()).isTrue();
        assertThat(reserver(m, j, 0, besoin(r, 2, 2)).reservee()).as("rejeu : rien n'est repris").isTrue();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(2);
    }

    @Test
    void reservationRefuseUnRunNonEligible() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        m.transition(j.productionId(), j.run(0), RunStatus.WAITING, RunStatus.SKIPPED, Map.of());

        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).etat()).isEqualTo(ResultatReservation.Etat.NON_ELIGIBLE);
        assertThat(m.reserverRessources(j.productionId(), 999_999_999L, List.of(besoin(r, 1, 1)), T0).etat())
                .as("run inconnu").isEqualTo(ResultatReservation.Etat.NON_ELIGIBLE);
        assertThat(m.ressourceUtilisee(r)).isZero();
    }

    @Test
    void libererRendLesJetons() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 2);
        long r = nouvelleRessource();
        reserver(m, j, 0, besoin(r, 1, 1));

        assertThat(m.libererRessources(j.productionId(), j.run(0))).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.libererRessources(j.productionId(), j.run(0))).as("rejeu : rien à rendre").isZero();
        assertThat(reserver(m, j, 1, besoin(r, 1, 1)).reservee()).isTrue();
    }

    @Test
    void deuxReservationsConcurrentesNeDepassentJamaisLaCapacite() throws Exception {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 40);
        long r = nouvelleRessource();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<Boolean>> fs = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                int n = i;
                fs.add(pool.submit(() -> reserver(m, j, n, besoin(r, 1, 5)).reservee()));
            }
            int ok = 0;
            for (java.util.concurrent.Future<Boolean> f : fs) {
                ok += f.get() ? 1 : 0;
            }
            assertThat(ok).isEqualTo(5);
            assertThat(m.ressourceUtilisee(r)).isEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- attente, transition réservée, compensation (tâche 2) ----

    private static final String MOTIF = "en attente de la ressource x";

    /** Run réservé puis mis en file (script 1 puis script 2), prêt à être pris. */
    private void reserverEtMettreEnFile(MagasinExecutions m, Jeu j, int i, long score, BesoinRessource... besoins) {
        assertThat(reserver(m, j, i, besoins).reservee()).isTrue();
        assertThat(m.preparerReserve(j.productionId(), j.run(i), score, T0)).isTrue();
    }

    @Test
    void compensationSiTransitionPerdue() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).reservee()).isTrue();
        // un opérateur arrête le run entre les deux scripts
        m.transition(j.productionId(), j.run(0), RunStatus.WAITING, RunStatus.SKIPPED, Map.of());

        assertThat(m.preparerReserve(j.productionId(), j.run(0), 5L, T0)).as("script 2 perdu").isFalse();
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(j.run(0));
        assertThat(m.libererRessources(j.productionId(), j.run(0))).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
    }

    @Test
    void preparerReserveDepuisWaitingEntreEnFile() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        reserverEtMettreEnFile(m, j, 0, 5, besoin(nouvelleRessource(), 1, 1));
        EtatRun run = m.run(j.productionId(), j.run(0)).orElseThrow();
        assertThat(run.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(run.motif()).isNull();
        assertThat(m.enFile(JobType.SHELL)).contains(j.run(0));
    }

    @Test
    void preparerReserveSansJetonsRefuse() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        assertThat(m.preparerReserve(j.productionId(), j.run(0), 5L, T0)).isFalse();
        assertThat(m.run(j.productionId(), j.run(0)).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void mettreEnAttenteInscritLeRunParScore() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 3);
        long r = nouvelleRessource();
        long[] scores = {30, 10, 20};
        for (int i = 0; i < 3; i++) {
            assertThat(m.mettreEnAttente(j.productionId(), j.run(i), r, scores[i], MOTIF)).isTrue();
        }
        EtatRun run = m.run(j.productionId(), j.run(0)).orElseThrow();
        assertThat(run.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(run.motif()).isEqualTo(MOTIF);
        assertThat(m.enAttente(r, 10)).extracting(RefRun::runId).containsExactly(j.run(1), j.run(2), j.run(0));
        assertThat(m.enAttente(r, 2)).hasSize(2);
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(j.run(0), j.run(1), j.run(2));
    }

    @Test
    void mettreEnAttenteRefuseUnRunDejaEnFile() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        reserverEtMettreEnFile(m, j, 0, 5, besoin(nouvelleRessource(), 1, 1));
        assertThat(m.mettreEnAttente(j.productionId(), j.run(0), nouvelleRessource(), 5L, MOTIF)).isFalse();
    }

    @Test
    void mettreEnAttenteDeNouveauDeplaceLeRun() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long a = nouvelleRessource();
        long b = nouvelleRessource();
        m.mettreEnAttente(j.productionId(), j.run(0), a, 7L, MOTIF);
        assertThat(m.mettreEnAttente(j.productionId(), j.run(0), b, null, "autre")).isTrue();
        assertThat(m.enAttente(b, 10)).extracting(RefRun::runId).containsExactly(j.run(0));
        assertThat(m.enAttente(a, 10)).as("retiré de l'ancienne attente").isEmpty();
        assertThat(m.run(j.productionId(), j.run(0)).orElseThrow().motif()).isEqualTo("autre");
    }

    @Test
    void sortirDAttenteConserveLeRangMemorise() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 2);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 1, 50, besoin(nouvelleRessource(), 1, 1)); // déjà en file au rang 50
        m.mettreEnAttente(j.productionId(), j.run(0), r, 10L, MOTIF);
        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).reservee()).as("éligible depuis l'attente").isTrue();

        assertThat(m.preparerReserve(j.productionId(), j.run(0), null, T0)).isTrue();

        assertThat(m.enFile(JobType.SHELL)).containsSequence(j.run(0), j.run(1));
        assertThat(m.enAttente(r, 10)).isEmpty();
        assertThat(m.run(j.productionId(), j.run(0)).orElseThrow().motif()).isNull();
    }

    private Prise prendreEtDemarrer(MagasinExecutions m, Jeu j) {
        Prise prise = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0).get(0);
        assertThat(m.demarrer(prise.productionId(), prise.runId(), prise.jeton(), T0).issue())
                .isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        return prise;
    }

    @Test
    void terminerLibereLesJetons() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        prendreEtDemarrer(m, j);
        assertThat(m.ressourceUtilisee(r)).as("un run RUNNING garde son jeton").isEqualTo(1);

        assertThat(m.terminer(j.productionId(), j.run(0), 1, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.FAITE);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.ressourcesLiberees(10)).contains(r);
    }

    @Test
    void uneFinPerdueNeLiberePas() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        prendreEtDemarrer(m, j);

        assertThat(m.terminer(j.productionId(), j.run(0), 9, RunStatus.DONE_OK, 0, null, T0)).isEqualTo(ResultatTransition.PERDUE);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
    }

    @Test
    void retryLibereEtRenvoieVersLaReservation() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        prendreEtDemarrer(m, j);

        assertThat(m.planifierRetry(j.productionId(), j.run(0), 1, 1, "KO", T0, T0.plusSeconds(60)))
                .isEqualTo(ResultatTransition.FAITE);
        assertThat(m.ressourceUtilisee(r)).as("jetons rendus au retry").isZero();

        m.relancerRetries(T0.plusSeconds(61), 10);

        assertThat(m.enFile(JobType.SHELL)).as("pas en file sans jetons").doesNotContain(j.run(0));
        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(j.run(0));
        assertThat(m.run(j.productionId(), j.run(0)).orElseThrow().motif()).isNotBlank();
        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).reservee()).as("éligible à une nouvelle réservation").isTrue();
        assertThat(m.preparerReserve(j.productionId(), j.run(0), null, T0.plusSeconds(61))).isTrue();
        assertThat(m.enFile(JobType.SHELL)).contains(j.run(0));
    }

    @Test
    void unRetryDUnJobSansRessourceVaDirectementEnFile() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        assertThat(m.preparer(j.productionId(), j.run(0), 5, T0)).isTrue();
        prendreEtDemarrer(m, j);
        m.planifierRetry(j.productionId(), j.run(0), 1, 1, "KO", T0, T0.plusSeconds(60));
        m.relancerRetries(T0.plusSeconds(61), 10);
        assertThat(m.enFile(JobType.SHELL)).contains(j.run(0));
        assertThat(m.aReserver(10)).isEmpty();
    }

    @Test
    void ressourcesLibereesSontRetirees() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserver(m, j, 0, besoin(r, 1, 1));
        m.libererRessources(j.productionId(), j.run(0));

        assertThat(m.ressourcesLiberees(10)).containsExactly(r);
        assertThat(m.ressourcesLiberees(10)).isEmpty();
    }

    @Test
    void retirerAttenteSupprimeUneEntreePerimee() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        m.mettreEnAttente(j.productionId(), j.run(0), r, 1L, MOTIF);
        m.retirerAttente(r, new RefRun(j.productionId(), j.run(0)));
        assertThat(m.enAttente(r, 10)).isEmpty();
    }

    // ---- balayage et TTL (tâche 3) ----

    private static final Instant APRES_TTL = T0.plusSeconds(3601);

    @Test
    void ttlLibereUneReservationAbandonnee() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));

        assertThat(m.balayerRessources(APRES_TTL)).isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.enFile(JobType.SHELL)).as("plus en file sans jeton").doesNotContain(j.run(0));
        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(j.run(0));
        EtatRun run = m.run(j.productionId(), j.run(0)).orElseThrow();
        assertThat(run.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(run.motif()).isNotBlank();
        assertThat(m.ressourcesLiberees(10)).contains(r);
        assertThat(reserver(m, j, 0, besoin(r, 1, 1)).reservee()).as("peut réserver de nouveau").isTrue();
    }

    @Test
    void ttlNeLiberePasUnRunEnCours() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        prendreEtDemarrer(m, j);

        assertThat(m.balayerRessources(T0.plusSeconds(7200))).isZero();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
    }

    @Test
    void ttlNeLiberePasUneRunPrisNonDemarre() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0);

        assertThat(m.balayerRessources(APRES_TTL)).isZero();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
    }

    @Test
    void ttlNeLiberePasUneReservationRecente() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));

        assertThat(m.balayerRessources(T0.plusSeconds(10))).isZero();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
        assertThat(m.enFile(JobType.SHELL)).contains(j.run(0));
    }

    @Test
    void balayageLibereUnRunTerminalSansCrochet() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        long r2 = nouvelleRessource();
        assertThat(reserver(m, j, 0, besoin(r, 1, 1), besoin(r2, 2, 3)).reservee()).isTrue();
        m.transition(j.productionId(), j.run(0), RunStatus.WAITING, RunStatus.SKIPPED, Map.of());

        assertThat(m.balayerRessources(T0.plusSeconds(1))).as("un run, toutes ses ressources").isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.ressourceUtilisee(r2)).isZero();
    }

    @Test
    void balayageLibereUnRunAbandonneParTransition() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        m.transition(j.productionId(), j.run(0), RunStatus.PENDING, RunStatus.ABORTED, Map.of());

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
    }

    @Test
    void balayageNeFaitRienPourUnRetryDejaLibere() {
        MagasinExecutions m = magasin();
        Jeu j = jeu(m, 1);
        long r = nouvelleRessource();
        reserverEtMettreEnFile(m, j, 0, 5, besoin(r, 1, 1));
        prendreEtDemarrer(m, j);
        m.planifierRetry(j.productionId(), j.run(0), 1, 1, "KO", T0, T0.plusSeconds(60));
        assertThat(m.reserverRessources(j.productionId(), j.run(0), List.of(besoin(r, 1, 1)), T0).reservee()).isFalse();

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isZero();
        assertThat(m.ressourceUtilisee(r)).isZero();
    }
}
