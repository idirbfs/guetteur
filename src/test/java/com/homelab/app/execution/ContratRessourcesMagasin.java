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
}
