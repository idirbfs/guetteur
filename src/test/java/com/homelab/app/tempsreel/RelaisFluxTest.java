package com.homelab.app.tempsreel;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** Lecture du stream des événements (magasin mémoire) et diffusion aux clients locaux, sans Spring. */
class RelaisFluxTest {

    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");

    private MagasinMemoire magasin;
    private TempsReelProperties proprietes;
    private SimpleMeterRegistry registre;
    private List<EvenementTempsReel> diffuses;
    private AtomicBoolean clients;
    private AtomicInteger resolutionsEnvironnement;
    private RelaisFlux relais;

    @BeforeEach
    void preparer() {
        magasin = new MagasinMemoire();
        proprietes = new TempsReelProperties();
        proprietes.setFluxLot(500);
        registre = new SimpleMeterRegistry();
        diffuses = new ArrayList<>();
        clients = new AtomicBoolean(true);
        resolutionsEnvironnement = new AtomicInteger();
        relais = new RelaisFlux(magasin, chaine -> {
            resolutionsEnvironnement.incrementAndGet();
            return chaine == 404 ? null : "ENV" + chaine;
        }, diffuses::add, clients::get, proprietes, new TempsReelMetrics(registre),
                new ClockService(Clock.fixed(T0, ZoneOffset.UTC), new com.homelab.app.scheduler.SchedulerProperties()));
        relais.cycle(); // curseur posé sur la fin (flux vide)
    }

    private void produire(long production, long chaine, long run) {
        magasin.creerProduction(new EtatProduction(production, chaine, LocalDate.of(2026, 11, 23), 0,
                ProductionStatus.PENDING, 1, null), List.of(new EtatRun(run, production, 1, 1, JobType.SHELL,
                RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
    }

    @Test
    void unRunDuFluxEstDiffuseAvecSonContexteEtLaTrameDuContrat() {
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD"));
        relais.cycle();
        assertThat(diffuses).hasSize(1);
        EvenementTempsReel e = diffuses.get(0);
        assertThat(e.type()).isEqualTo(EvenementTempsReel.Type.RUN_UPDATED);
        assertThat(e).extracting(EvenementTempsReel::chainId, EvenementTempsReel::productionId,
                        EvenementTempsReel::runId, EvenementTempsReel::statut, EvenementTempsReel::codeEnvironnement)
                .containsExactly(42L, 7L, 9L, "RUNNING", "PROD");
        assertThat(e.versJson()).matches("\\{\"type\":\"RUN_UPDATED\",\"chainId\":42,\"productionId\":7,\"runId\":9,"
                + "\"status\":\"RUNNING\",\"ts\":\"[^\"]+\"\\}").doesNotContain("PROD");
        assertThat(resolutionsEnvironnement).hasValue(0); // contexte porté par l'événement : aucune résolution
    }

    @Test
    void unEvenementDeProductionEstDiffuse() {
        magasin.injecterEvenement(new Evenement("x", 7, 0, RunStatus.DONE_KO, 42, "PROD"));
        relais.cycle();
        assertThat(diffuses).hasSize(1);
        assertThat(diffuses.get(0).type()).isEqualTo(EvenementTempsReel.Type.PRODUCTION_UPDATED);
        assertThat(diffuses.get(0).versJson()).contains("\"runId\":null").contains("\"status\":\"DONE_KO\"");
    }

    @Test
    void contexteResoluParLaProductionQuandLEvenementNEnPortePas() {
        produire(70, 5, 71); // la création ne publie pas : seul le CAS suivant publie
        magasin.transition(70, 71, RunStatus.WAITING, RunStatus.PENDING, java.util.Map.of());
        magasin.transition(70, 71, RunStatus.PENDING, RunStatus.RUNNING, java.util.Map.of());
        relais.cycle();
        assertThat(diffuses).extracting(EvenementTempsReel::statut).containsExactly("PENDING", "RUNNING");
        assertThat(diffuses).allSatisfy(e -> {
            assertThat(e.chainId()).isEqualTo(5L);
            assertThat(e.codeEnvironnement()).isEqualTo("ENV5");
        });
    }

    @Test
    void chaineIntrouvableAbandonneEtCompte() {
        magasin.injecterEvenement(new Evenement("x", 8, 9, RunStatus.RUNNING, 404, null));
        magasin.injecterEvenement(new Evenement("x", 999, 9, RunStatus.RUNNING, 0, null)); // production inconnue
        magasin.injecterEvenement(new Evenement("x", 8, 10, RunStatus.RUNNING, 6, null));
        relais.cycle();
        assertThat(diffuses).extracting(EvenementTempsReel::runId).containsExactly(10L);
        assertThat(registre.get("scheduler_realtime_events_lost_total").tag("raison", "resolution").counter().count())
                .isEqualTo(2.0);
    }

    @Test
    void sansClientLeCurseurSuitLaFinEtLePremierClientNeRecoitPasLAncien() {
        clients.set(false);
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD"));
        relais.cycle();
        assertThat(diffuses).isEmpty();
        clients.set(true);
        relais.cycle();
        assertThat(diffuses).as("l'événement d'avant la connexion n'est pas rejoué").isEmpty();
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.DONE_OK, 42, "PROD"));
        relais.cycle();
        assertThat(diffuses).extracting(EvenementTempsReel::statut).containsExactly("DONE_OK");
    }

    @Test
    void chaqueEvenementEstDiffuseUneSeuleFois() {
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD"));
        relais.cycle();
        relais.cycle();
        relais.cycle();
        assertThat(diffuses).hasSize(1);
    }

    @Test
    void unFluxPlusGrandQueLeLotEstVideEnUnCycle() {
        proprietes.setFluxLot(100);
        for (int i = 0; i < 250; i++) {
            magasin.injecterEvenement(new Evenement("x", 7, 100 + i, RunStatus.RUNNING, 42, "PROD"));
        }
        relais.cycle();
        assertThat(diffuses).hasSize(250);
        assertThat(diffuses.stream().map(EvenementTempsReel::runId).distinct()).hasSize(250);
    }

    @Test
    void uneErreurDuMagasinNeFaitPasAvancerLeCurseur() {
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD"));
        AtomicBoolean panne = new AtomicBoolean(true);
        MagasinExecutions intermittent = (MagasinExecutions) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{MagasinExecutions.class}, (p, m, a) -> {
                    if (panne.get() && m.getName().equals("evenements")) {
                        throw new IllegalStateException("redis coupé");
                    }
                    try {
                        return m.invoke(magasin, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        List<EvenementTempsReel> locaux = new ArrayList<>();
        RelaisFlux fragile = new RelaisFlux(intermittent, c -> "E", locaux::add, clients::get, proprietes,
                new TempsReelMetrics(registre), new ClockService(Clock.fixed(T0, ZoneOffset.UTC),
                new com.homelab.app.scheduler.SchedulerProperties()));
        fragile.cycle(); // curseur posé sur la fin : l'événement ci-dessus est antérieur
        magasin.injecterEvenement(new Evenement("x", 7, 10, RunStatus.DONE_OK, 42, "PROD"));
        fragile.cycle(); // panne : ne lève pas
        assertThat(registre.get("scheduler_realtime_events_lost_total").tag("raison", "flux").counter().count())
                .isEqualTo(1.0);
        assertThat(locaux).isEmpty();
        panne.set(false);
        fragile.cycle();
        assertThat(locaux).extracting(EvenementTempsReel::runId).containsExactly(10L); // rejoué, une seule fois
    }

    @Test
    void unIdentifiantDeFluxRealisteDonneLHorodatage() {
        MagasinExecutions realiste = (MagasinExecutions) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{MagasinExecutions.class}, (p, m, a) -> switch (m.getName()) {
                    case "finDuFlux" -> "0-0";
                    case "evenements" -> a[0].equals("0-0")
                            ? List.of(new Evenement("1795000000000-3", 7, 9, RunStatus.RUNNING, 42, "PROD")) : List.of();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        List<EvenementTempsReel> locaux = new ArrayList<>();
        RelaisFlux r = new RelaisFlux(realiste, c -> "E", locaux::add, clients::get, proprietes,
                new TempsReelMetrics(registre), new ClockService(Clock.fixed(T0, ZoneOffset.UTC),
                new com.homelab.app.scheduler.SchedulerProperties()));
        r.cycle();
        r.cycle();
        assertThat(locaux).hasSize(1);
        assertThat(locaux.get(0).ts()).isEqualTo(Instant.ofEpochMilli(1795000000000L));
    }

    @Test
    void lHorodatageVientDeLIdentifiantDuFluxOuDeLHorloge() {
        magasin.injecterEvenement(new Evenement("x", 7, 9, RunStatus.RUNNING, 42, "PROD")); // id "1-0" : implausible
        relais.cycle();
        assertThat(diffuses.get(0).ts()).isEqualTo(T0);
    }
}
