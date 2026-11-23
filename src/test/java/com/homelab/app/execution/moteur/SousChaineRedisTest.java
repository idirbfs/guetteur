package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Sous-chaînes en mode redis : la clôture de la fille conclut le run parent ; exécution SHELL réelle. */
class SousChaineRedisTest extends RedisTestBase {

    private static final AtomicInteger N = new AtomicInteger();

    private Environment env() {
        return env("SCR-" + N.incrementAndGet());
    }

    private EtatProduction fille(Chain c) {
        return fille(c, DATE).orElseThrow();
    }

    @Test
    void laFilleReussitEtLEtapeAussi() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "true");
        Chain a = chaine(e, "parent");
        ChainStep a1 = shell(a, "a1", "true");
        ChainStep sc = sub(a, "lancer-fille", b);
        ChainStep apres = shell(a, "apres", "true");
        dep(sc, a1);
        dep(apres, sc);
        long avantP = productions.count();
        long avantR = runs.count();
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        EtatProduction pb = fille(b);
        assertThat(pb.statut()).isEqualTo(ProductionStatus.DONE_OK);
        EtatRun runSc = runDe(pa, sc);
        assertThat(runSc.statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.sortie(pa, runSc.id())).as("lien lisible après la fin du run").contains("subchain:" + pb.id());
        assertThat(pb.parentRunId()).isEqualTo(runSc.id());
        assertThat(pb.parentProductionId()).isEqualTo(pa);
        assertThat(runDe(pa, apres).statut()).isEqualTo(RunStatus.DONE_OK);
        toutEstDansLeMagasin(avantP, avantR);
    }

    @Test
    void laFilleEnEchecFaitEchouerLEtapeEtSauteLAval() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "exit 3");
        Chain a = chaine(e, "parent");
        ChainStep sc = sub(a, "lancer-fille", b);
        ChainStep apres = shell(a, "apres", "true");
        dep(apres, sc);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(fille(b).statut()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runDe(pa, sc).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).details()).contains("DONE_KO");
        assertThat(runDe(pa, apres).statut()).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void dateDeLaFilleEstCelleDuParentPlusLeDecalage() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "true");
        Chain a = chaine(e, "parent");
        etape(a, "veille", JobType.SUB_CHAIN, payload(b, -1), 0, 1);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(b, DATE.minusDays(1))).isPresent();
        assertThat(fille(b, DATE)).isEmpty();
    }

    @Test
    void sousChainesImbriqueesSurTroisNiveaux() throws Exception {
        Environment e = env();
        Chain c = chaine(e, "niveau-c");
        shell(c, "c1", "true");
        Chain b = chaine(e, "niveau-b");
        sub(b, "vers-c", c);
        Chain a = chaine(e, "niveau-a");
        sub(a, "vers-b", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(b).statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(c).statut()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void cibleParNomDansLEnvironnementDuJob() throws Exception {
        Environment e = env();
        Chain locale = chaine(e, "locale");
        shell(locale, "l1", "true");
        Chain a = chaine(e, "parent");
        etape(a, "par-nom", JobType.SUB_CHAIN, "{\"chain\": \"locale\"}", 0, 1);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(fille(locale).statut()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void plusieursSousChainesSeDeroulentEnParallele() throws Exception {
        Environment e = env();
        Chain b1 = chaine(e, "fille-1");
        shell(b1, "b", "sleep 1");
        Chain b2 = chaine(e, "fille-2");
        shell(b2, "b", "sleep 1");
        Chain a = chaine(e, "parent");
        sub(a, "s1", b1);
        sub(a, "s2", b2);
        long pa = produire(a, DATE);

        long debut = System.currentTimeMillis();
        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(System.currentTimeMillis() - debut).as("en parallèle : pas 2 s en série").isLessThan(1900);
    }

    @Test
    void deuxEtapesVisantLaMemeFilleLaPartagent() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "true");
        Chain a = chaine(e, "parent");
        ChainStep s1 = sub(a, "s1", b);
        ChainStep s2 = sub(a, "s2", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pa, s1).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runDe(pa, s2).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.derniereOccurrence(b.getId(), DATE)).hasValue(0);
    }

    @Test
    void filleDejaTermineeOkEstAdopteeSansRienRejouer() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "true");
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        Chain a = chaine(e, "parent");
        ChainStep sc = sub(a, "s", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pa, sc).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.sortie(pa, runDe(pa, sc).id())).contains("subchain:" + pb);
    }

    @Test
    void filleDejaEnCoursEstAdopteeEtAttendue() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "sleep 1");
        long pb = produire(b, DATE);
        Chain a = chaine(e, "parent");
        ChainStep sc = sub(a, "s", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pb)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pa, sc).fin()).isAfterOrEqualTo(magasin.runs(pb).get(0).fin());
    }

    @Test
    void filleEnEchecCreeeParUneAutreOrigineFaitEchouerLEtape() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "exit 3");
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        Chain a = chaine(e, "parent");
        ChainStep sc = sub(a, "s", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runDe(pa, sc).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).details()).contains("n'a pas été créée par cette étape");
        assertThat(statut(pb)).as("ce qui appartient à autrui n'est pas repris").isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void chaineCibleSansEtapeActiveEstRefusee() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "vide");
        Chain a = chaine(e, "parent");
        ChainStep sc = sub(a, "s", b);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(runDe(pa, sc).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).details()).contains("aucune étape active");
        assertThat(fille(b, DATE)).isEmpty();
    }

    @Test
    void payloadOuCibleInvalideEchoueSansNouvelleTentative() throws Exception {
        Environment e = env();
        Chain a = chaine(e, "parent");
        ChainStep mauvais = etape(a, "json", JobType.SUB_CHAIN, "{pas du json", 3, 1);
        ChainStep inconnue = etape(a, "inconnue", JobType.SUB_CHAIN, "{\"chainId\": 987654321}", 3, 1);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        for (ChainStep s : new ChainStep[]{mauvais, inconnue}) {
            EtatRun r = runDe(pa, s);
            assertThat(r.statut()).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.tentative()).as("erreur déterministe : une seule tentative").isEqualTo(1);
        }
    }

    @Test
    void cycleForgeEstRefuse() throws Exception {
        Environment e = env();
        Chain a = chaine(e, "a");
        Chain b = chaine(e, "b");
        ChainStep ab = sub(a, "vers-b", b);
        sub(b, "vers-a", a);
        shell(b, "b1", "true");
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(runDe(pa, ab).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, ab).details()).containsIgnoringCase("cycle");
        assertThat(fille(b, DATE)).isEmpty();
    }

    @Test
    void variablesEtSortiesRefuseesEnModeRedis() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "true");
        Chain a = chaine(e, "parent");
        ChainStep sc = etape(a, "s", JobType.SUB_CHAIN,
                "{\"chainId\": " + b.getId() + ", \"variables\": {\"X\": \"Y\"}}", 0, 1);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        assertThat(runDe(pa, sc).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runDe(pa, sc).details()).contains("non gérées");
        assertThat(fille(b, DATE)).isEmpty();
    }

    @Test
    void uneNouvelleTentativeDeLEtapeReprendLaFille() throws Exception {
        Environment e = env();
        Chain b = chaine(e, "fille");
        shell(b, "b1", "exit 1");
        Chain a = chaine(e, "parent");
        ChainStep sc = etape(a, "s", JobType.SUB_CHAIN, payload(b, 0), 1, 1);
        long pa = produire(a, DATE);

        avancerJusquaFin(pa);

        EtatRun r = runDe(pa, sc);
        assertThat(r.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.tentative()).as("1 tentative + 1 retry").isEqualTo(2);
        assertThat(magasin.derniereOccurrence(b.getId(), DATE)).hasValue(0);
        assertThat(fille(b).statut()).isEqualTo(ProductionStatus.DONE_KO);
    }
}
