package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exécution d'une étape SUB_CHAIN : la production fille est créée (ou adoptée), l'étape attend sa fin sans
 * bloquer de fil, et son résultat devient celui de l'étape. Exécution SHELL réelle pour les chaînes filles.
 */
class SubChainEngineTest extends SubChainTestBase {

    // ---- Nominal ----

    @Test
    void laFilleReussitEtLEtapeAussi() throws Exception {
        Application app = app("SCE-OK");
        Chain b = chain(app, "fille");
        shell(b, "b1", "true");
        Chain a = chain(app, "parent");
        ChainStep a1 = shell(a, "a1", "true");
        ChainStep sc = sub(a, "lancer-fille", b);
        ChainStep apres = shell(a, "apres", "true");
        dep(sc, a1);
        dep(apres, sc);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        Production pb = fille(b, DATE);
        assertThat(pb.getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        Run runSc = runDe(pa, sc);
        assertThat(runSc.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runSc.getOutputRef()).isEqualTo("subchain:" + pb.getId());
        assertThat(pb.getParentRunId()).as("la fille sait quel run l'a créée").isEqualTo(runSc.getId());
        assertThat(runDe(pa, apres).getStatus()).as("l'aval de l'étape sous-chaîne s'exécute").isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void laFilleEnEchecFaitEchouerLEtapeEtSauteLAval() throws Exception {
        Application app = app("SCE-KO");
        Chain b = chain(app, "fille");
        shell(b, "b1", "exit 3");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "lancer-fille", b);
        ChainStep apres = shell(a, "apres", "true");
        dep(apres, sc);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(fille(b, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_KO);
        Run runSc = runDe(pa, sc);
        assertThat(runSc.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runSc.getDetails()).contains("DONE_KO");
        assertThat(runDe(pa, apres).getStatus()).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void dateDeLaFilleEstCelleDuParentPlusLeDecalage() throws Exception {
        Application app = app("SCE-DATE");
        Chain b = chain(app, "fille");
        shell(b, "b1", "true");
        Chain a = chain(app, "parent");
        sub(a, "veille", payload(b, -1));
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(productionsDe(b)).extracting(Production::getDateProduction)
                .containsExactly(DATE.minusDays(1));
    }

    @Test
    void sousChainesImbriqueesSurTroisNiveaux() throws Exception {
        Application app = app("SCE-NIV");
        Chain c = chain(app, "niveau-c");
        shell(c, "c1", "true");
        Chain b = chain(app, "niveau-b");
        sub(b, "vers-c", c);
        Chain a = chain(app, "niveau-a");
        sub(a, "vers-b", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(b, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(c, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(c, DATE).getParentRunId())
                .isEqualTo(runRepository.findByProductionId(fille(b, DATE).getId()).get(0).getId());
    }

    @Test
    void ciblesParNomDansLApplicationDuJobEtDansUneAutreApplication() throws Exception {
        Application dwh = app("SCE-DWH");
        Application cpt = app("SCE-CPT");
        Chain locale = chain(cpt, "locale");
        shell(locale, "l1", "true");
        Chain distante = chain(dwh, "distante");
        shell(distante, "d1", "true");
        Chain a = chain(cpt, "parent");
        sub(a, "par-nom-local", "{\"chain\": \"locale\"}");
        sub(a, "par-nom-distant", "{\"chain\": \"distante\", \"application\": \"SCE-DWH\"}");
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(locale, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(distante, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_OK);
    }

    // ---- Non-blocage, parallélisme ----

    @Test
    void plusieursSousChainesSeDeroulentEnParalleleSansBloquerLeTick() throws Exception {
        Application app = app("SCE-PAR");
        Chain b1 = chain(app, "fille-1");
        Chain b2 = chain(app, "fille-2");
        Chain b3 = chain(app, "fille-3");
        for (Chain b : List.of(b1, b2, b3)) {
            shell(b, "lent", "sleep 2");
        }
        Chain a = chain(app, "parent");
        ChainStep s1 = sub(a, "s1", b1);
        ChainStep s2 = sub(a, "s2", b2);
        ChainStep s3 = sub(a, "s3", b3);
        Production pa = produire(a, DATE);

        // un seul avancement : les trois filles existent, aucun appel n'a attendu leur fin
        long debut = System.currentTimeMillis();
        runScheduler.advance();
        runScheduler.advance();
        assertThat(System.currentTimeMillis() - debut).as("le tick ne bloque pas pendant la fille").isLessThan(1500);
        assertThat(List.of(b1, b2, b3)).allSatisfy(b -> assertThat(productionsDe(b)).hasSize(1));
        assertThat(List.of(s1, s2, s3)).allSatisfy(s -> assertThat(runDe(pa, s).getStatus()).isEqualTo(RunStatus.RUNNING));

        avancerJusquaFin(pa);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void deuxEtapesVisantLaMemeFilleLaPartagent() throws Exception {
        Application app = app("SCE-PART");
        Chain b = chain(app, "fille");
        shell(b, "b1", "true");
        Chain a = chain(app, "parent");
        ChainStep s1 = sub(a, "s1", b);
        ChainStep s2 = sub(a, "s2", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionsDe(b)).as("une seule production pour (chaîne, date)").hasSize(1);
        assertThat(runDe(pa, s1).getOutputRef()).isEqualTo(runDe(pa, s2).getOutputRef());
        assertThat(List.of(s1, s2)).allSatisfy(s -> assertThat(runDe(pa, s).getStatus()).isEqualTo(RunStatus.DONE_OK));
    }

    // ---- Production fille déjà existante ----

    @Test
    void filleDejaTermineeOkEstAdopteeSansRienRejouer() throws Exception {
        Application app = app("SCE-ADOK");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "exit 1"); // rejouée, elle échouerait
        Production existante = productionTerminee(b, DATE, ProductionStatus.DONE_OK);
        Run runB = run(existante, b1, RunStatus.DONE_OK);
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pa, sc).getOutputRef()).isEqualTo("subchain:" + existante.getId());
        assertThat(productionsDe(b)).hasSize(1);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getAttempt()).isEqualTo(1);
        assertThat(relire(existante).getParentRunId()).isNull();
    }

    @Test
    void filleDejaEnCoursEstAdopteeEtAttendue() throws Exception {
        Application app = app("SCE-ADRUN");
        Chain b = chain(app, "fille");
        shell(b, "b1", "true");
        Production existante = produire(b, DATE); // lancée par ailleurs (déclencheur, autre parent)
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(existante)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionsDe(b)).hasSize(1);
        assertThat(relire(existante).getParentRunId()).as("adoptée, pas créée par l'étape").isNull();
        assertThat(runDe(pa, sc).getOutputRef()).isEqualTo("subchain:" + existante.getId());
    }

    @Test
    void filleEnEchecCreeeParUneAutreOrigineFaitEchouerLEtape() throws Exception {
        Application app = app("SCE-ADKO");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "true");
        Production existante = productionTerminee(b, DATE, ProductionStatus.DONE_KO);
        Run runB = run(existante, b1, RunStatus.DONE_KO);
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).getDetails()).contains("n'a pas été créée par cette étape");
        assertThat(relire(existante).getStatus()).as("on ne reprend pas ce qui appartient à autrui")
                .isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void chaineCibleSansEtapeActiveEstRefusee() throws Exception {
        Application app = app("SCE-VIDE");
        Chain b = chain(app, "vide");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).getDetails()).contains("aucune étape active");
        assertThat(productionsDe(b)).isEmpty();
    }

    // ---- Payload / cible invalides (définitifs : une seule tentative) ----

    @Test
    void payloadOuCibleInvalideEchoueSansNouvelleTentative() throws Exception {
        Application app = app("SCE-INV");
        Chain a = chain(app, "parent");
        ChainStep mauvais = etape(a, "json", JobType.SUB_CHAIN, "{pas du json", 3, 1);
        ChainStep inconnue = etape(a, "inconnue", JobType.SUB_CHAIN, "{\"chainId\": 987654321}", 3, 1);
        ChainStep ambigue = etape(a, "nom-inconnu", JobType.SUB_CHAIN, "{\"chain\": \"n'existe-pas\"}", 3, 1);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(List.of(mauvais, inconnue, ambigue)).allSatisfy(s -> {
            Run r = runDe(pa, s);
            assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getAttempt()).as("erreur déterministe : pas de nouvelle tentative").isEqualTo(1);
        });
        assertThat(runDe(pa, mauvais).getDetails()).contains("JSON");
        assertThat(runDe(pa, inconnue).getDetails()).contains("introuvable");
    }

    // ---- Cycle et profondeur à l'exécution (filet contre un contournement de la validation) ----

    @Test
    void cycleForgeEstRefuseALExecutionSansRecursion() throws Exception {
        Application app = app("SCE-CYC");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        ChainStep ab = sub(a, "vers-b", b);
        sub(b, "vers-a", a);
        shell(b, "b1", "true");
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        Run r = runDe(pa, ab);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).containsIgnoringCase("cycle");
        assertThat(productionsDe(b)).as("aucune production fille créée").isEmpty();
    }

    @Test
    void chaineQuiSeCibleElleMemeEstRefusee() throws Exception {
        Application app = app("SCE-AUTO");
        Chain a = chain(app, "a");
        ChainStep s = sub(a, "vers-a", payload(a, 1));
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(runDe(pa, s).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, s).getDetails()).containsIgnoringCase("cycle");
        assertThat(productionsDe(a)).hasSize(1);
    }

    @Test
    void profondeurMaximaleALExecution() throws Exception {
        Application app = app("SCE-PROF");
        // c0 -> c1 -> ... -> c6 : 6 arcs, au-delà du maximum par défaut (5)
        Chain precedente = chain(app, "c6");
        shell(precedente, "fin", "true");
        Chain tete = precedente;
        for (int i = 5; i >= 0; i--) {
            Chain c = chain(app, "c" + i);
            sub(c, "vers-c" + (i + 1), tete);
            tete = c;
        }
        ChainStep premier = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(tete.getId()).get(0);
        Production p = produire(tete, DATE);

        avancerJusquaFin(p);

        Run r = runDe(p, premier);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).containsIgnoringCase("profondeur");
    }

    @Test
    void profondeurAuMaximumEstAcceptee() throws Exception {
        Application app = app("SCE-PMAX");
        // c0 -> ... -> c5 : 5 arcs = le maximum par défaut
        Chain tete = chain(app, "c5");
        shell(tete, "fin", "true");
        Chain racine = tete;
        for (int i = 4; i >= 0; i--) {
            Chain c = chain(app, "c" + i);
            sub(c, "vers-c" + (i + 1), tete);
            tete = c;
            racine = c;
        }
        Production p = produire(racine, DATE);

        avancerJusquaFin(p);

        assertThat(statut(p)).isEqualTo(ProductionStatus.DONE_OK);
    }

    // ---- Reprise, retry, forcer OK ----

    @Test
    void repriseDuParentReprendLaFilleCreeeParLEtape() throws Exception {
        Application app = app("SCE-REP");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "exit 1");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        avancerJusquaFin(pa);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        Production pb = fille(b, DATE);
        assertThat(pb.getStatus()).isEqualTo(ProductionStatus.DONE_KO);

        // l'opérateur corrige la cause puis reprend la production parente
        Job job = b1.getJob();
        job.setTaskPayload("true");
        jobRepository.save(job);
        operatorService.resumeProduction(pa.getId(), "alice");
        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionsDe(b)).as("la même production fille est reprise, pas une nouvelle").hasSize(1);
        assertThat(relire(pb).getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runRepository.findByProductionId(pb.getId())).hasSize(1);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(auditRepository.findAll()).anySatisfy(l -> {
            assertThat(l.getAction()).isEqualTo("RESUME_PRODUCTION");
            assertThat(l.getTarget()).isEqualTo("production " + pb.getId());
        });
    }

    @Test
    void repriseDuParentQuandLaFilleEtaitDejaReprise() throws Exception {
        Application app = app("SCE-REP2");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "exit 1");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        avancerJusquaFin(pa);
        Production pb = fille(b, DATE);
        Job job = b1.getJob();
        job.setTaskPayload("true");
        jobRepository.save(job);
        // l'opérateur reprend d'abord la fille, qui se termine OK ; l'étape parente reste en échec
        operatorService.resumeProduction(pb.getId(), "alice");
        avancerJusqua("fille OK", () -> statut(pb) == ProductionStatus.DONE_OK);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.DONE_KO);

        operatorService.resumeProduction(pa.getId(), "alice");
        avancerJusquaFin(pa);

        assertThat(statut(pa)).as("la fille DONE_OK est adoptée").isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionsDe(b)).hasSize(1);
    }

    @Test
    void uneNouvelleTentativeDeLEtapeReprendLaFille() throws Exception {
        Application app = app("SCE-RETRY");
        Chain b = chain(app, "fille");
        shell(b, "b1", "exit 1");
        Chain a = chain(app, "parent");
        ChainStep sc = etape(a, "s", JobType.SUB_CHAIN, payload(b), 1, 1);
        Production pa = produire(a, DATE);

        avancerJusquaFin(pa);

        Run r = runDe(pa, sc);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getAttempt()).as("1 tentative + 1 retry").isEqualTo(2);
        assertThat(productionsDe(b)).hasSize(1);
        assertThat(fille(b, DATE).getStatus()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void forcerOkLEtapeNeToucheLaPasLaFille() throws Exception {
        Application app = app("SCE-FORCE");
        Chain b = chain(app, "fille");
        shell(b, "b1", "exit 1");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        ChainStep apres = shell(a, "apres", "true");
        dep(apres, sc);
        Production pa = produire(a, DATE);
        avancerJusquaFin(pa);
        Run runSc = runDe(pa, sc);

        operatorService.forceOk(runSc.getId(), "alice");
        avancerJusquaFin(pa);

        assertThat(runRepository.findById(runSc.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runDe(pa, apres).getStatus()).as("l'aval est débloqué").isEqualTo(RunStatus.DONE_OK);
        assertThat(fille(b, DATE).getStatus()).as("la fille reste en échec").isEqualTo(ProductionStatus.DONE_KO);
    }

    // ---- Abort ----

    @Test
    void abortDeLaProductionParentePropageLArretALaFilleCreee() throws Exception {
        Application app = app("SCE-ABP");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "sleep 30");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        avancerJusqua("fille en cours", () -> productionRepository.findByChainIdAndDateProduction(b.getId(), DATE)
                .map(p -> runRepository.findByProductionId(p.getId()).stream()
                        .anyMatch(r -> r.getStatus() == RunStatus.RUNNING)).orElse(false));
        Production pb = fille(b, DATE);

        operatorService.abortProduction(pa.getId(), "alice");

        assertThat(relire(pb).getStatus()).isEqualTo(ProductionStatus.ABORTED);
        assertThat(runDe(pb, b1).getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.ABORTED);
        assertThat(auditRepository.findAll()).anySatisfy(l -> {
            assertThat(l.getAction()).isEqualTo("ABORT_PRODUCTION");
            assertThat(l.getTarget()).isEqualTo("production " + pb.getId());
        });
    }

    @Test
    void abortDeLEtapeSeulePropageLArretALaFille() throws Exception {
        Application app = app("SCE-ABR");
        Chain b = chain(app, "fille");
        shell(b, "b1", "sleep 30");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        avancerJusqua("fille en cours", () -> productionRepository.findByChainIdAndDateProduction(b.getId(), DATE).isPresent()
                && runDe(pa, sc).getStatus() == RunStatus.RUNNING);
        Production pb = fille(b, DATE);

        operatorService.abortRun(runDe(pa, sc).getId(), "alice");

        assertThat(relire(pb).getStatus()).isEqualTo(ProductionStatus.ABORTED);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void abortDuParentNArretePasUneFilleAdoptee() throws Exception {
        Application app = app("SCE-ABA");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "sleep 30");
        Production existante = produire(b, DATE); // lancée par ailleurs
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        avancerJusqua("étape en attente de la fille", () -> runDe(pa, sc).getStatus() == RunStatus.RUNNING
                && runDe(existante, b1).getStatus() == RunStatus.RUNNING);

        operatorService.abortProduction(pa.getId(), "alice");

        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(relire(existante).getStatus()).as("la fille adoptée appartient à autrui").isNotEqualTo(ProductionStatus.ABORTED);
        assertThat(runDe(existante, b1).getStatus()).isEqualTo(RunStatus.RUNNING);
        // nettoyage : arrêt du processus de fond
        operatorService.abortProduction(existante.getId(), "nettoyage");
    }

    @Test
    void abortDirectDeLaFilleFaitEchouerLEtapeSansNouvelleTentative() throws Exception {
        Application app = app("SCE-ABD");
        Chain b = chain(app, "fille");
        shell(b, "b1", "sleep 30");
        Chain a = chain(app, "parent");
        ChainStep sc = etape(a, "s", JobType.SUB_CHAIN, payload(b), 2, 1);
        Production pa = produire(a, DATE);
        avancerJusqua("fille en cours", () -> productionRepository.findByChainIdAndDateProduction(b.getId(), DATE).isPresent()
                && runDe(pa, sc).getStatus() == RunStatus.RUNNING);
        Production pb = fille(b, DATE);

        operatorService.abortProduction(pb.getId(), "alice");
        avancerJusquaFin(pa);

        Run r = runDe(pa, sc);
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getAttempt()).as("décision d'un opérateur : pas de reprise automatique").isEqualTo(1);
        assertThat(r.getDetails()).contains("ABORTED");
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
    }

    // ---- Redémarrage : l'état se reconstruit depuis la base ----

    @Test
    void apresRedemarrageLePollRelitLaFilleTerminee() throws Exception {
        Application app = app("SCE-RED1");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "true");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        // état laissé en base par un orchestrateur arrêté : étape RUNNING reliée à une fille qui a fini entre-temps
        Production pb = productionTerminee(b, DATE, ProductionStatus.DONE_OK);
        run(pb, b1, RunStatus.DONE_OK);
        Run runSc = runDe(pa, sc);
        passerRunning(runSc.getId(), Instant.now());
        jdbcSetOutputRef(runSc.getId(), "subchain:" + pb.getId());

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pa, sc).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void apresRedemarrageUnLancementPerduEstRepris() throws Exception {
        Application app = app("SCE-RED2");
        Chain b = chain(app, "fille");
        shell(b, "b1", "true");
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        // arrêt entre le passage en RUNNING et la création de la fille : RUNNING, aucun lien, aucune fille
        Run runSc = runDe(pa, sc);
        passerRunning(runSc.getId(), Instant.now());
        assertThat(productionsDe(b)).isEmpty();

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(productionsDe(b)).hasSize(1);
        assertThat(fille(b, DATE).getParentRunId()).isEqualTo(runSc.getId());
    }

    @Test
    void lesRunsSubChainNeSontJamaisReconcilesCommeOrphelins() throws Exception {
        Application app = app("SCE-ORPH");
        Chain b = chain(app, "fille");
        ChainStep b1 = shell(b, "b1", "sleep 30");
        Production pb = produire(b, DATE);
        passerRunning(runDe(pb, b1).getId(), Instant.now());
        Chain a = chain(app, "parent");
        ChainStep sc = sub(a, "s", b);
        Production pa = produire(a, DATE);
        Run runSc = runDe(pa, sc);
        passerRunning(runSc.getId(), Instant.now().minusSeconds(5 * 3600));
        jdbcSetOutputRef(runSc.getId(), "subchain:" + pb.getId());

        runScheduler.reconcileOrphans();

        assertThat(runRepository.findById(runSc.getId()).orElseThrow().getStatus())
                .as("l'état de l'étape est en base : le poll le relit, pas d'orphelin").isEqualTo(RunStatus.RUNNING);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** Run laissé RUNNING en base par un orchestrateur arrêté (tentative 1). */
    private void passerRunning(Long runId, Instant debut) {
        jdbc.update("UPDATE run SET status = 'RUNNING', attempt = 1, started_at = ? WHERE id = ?",
                java.sql.Timestamp.from(debut), runId);
    }

    private void jdbcSetOutputRef(Long runId, String ref) {
        jdbc.update("UPDATE run SET output_ref = ? WHERE id = ?", ref, runId);
    }
}
