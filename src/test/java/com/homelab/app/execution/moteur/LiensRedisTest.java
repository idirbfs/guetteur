package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Liens entre applications en mode redis : barrière, conditions, SKIPPED, exécution SHELL réelle. */
class LiensRedisTest extends RedisTestBase {

    private static final AtomicInteger N = new AtomicInteger();

    private Environment env;
    private Chain a;
    private Chain b;
    private ChainStep etapeA;
    private ChainStep etapeB;

    private void preparer(String commandeA, DependencyCondition condition) {
        env = env("LRD-" + N.incrementAndGet());
        a = chaine(env, "source");
        b = chaine(env, "dependante");
        etapeA = shell(a, "a1", commandeA);
        etapeB = shell(b, "b1", "true");
        liens.save(new ChainLink(a.getId(), b.getId(), condition));
    }

    @Test
    void bAttendAPuisDemarre() throws Exception {
        preparer("sleep 1", DependencyCondition.ON_SUCCESS);
        long pa = produire(a, DATE);
        long pb = produire(b, DATE);

        avancerPendant(300);
        assertThat(runDe(pb, etapeB).statut()).as("B attend la fin de A").isEqualTo(RunStatus.WAITING);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.PENDING);

        avancerJusquaFin(pb);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(runDe(pb, etapeB).debut()).isAfterOrEqualTo(runDe(pa, etapeA).fin());
    }

    @Test
    void conditionSuccesAEchecBEstSautee() throws Exception {
        preparer("exit 1", DependencyCondition.ON_SUCCESS);
        long pa = produire(a, DATE);
        long pb = produire(b, DATE);
        avancerJusquaFin(pa);
        avancerJusquaFin(pb);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(statut(pb)).as("SKIPPED n'est pas un échec").isEqualTo(ProductionStatus.SKIPPED);
        assertThat(runDe(pb, etapeB).statut()).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void conditionEchecAEchecBDemarre() throws Exception {
        preparer("exit 1", DependencyCondition.ON_FAILURE);
        long pa = produire(a, DATE);
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void conditionToujoursBDemarreApresEchec() throws Exception {
        preparer("exit 1", DependencyCondition.ALWAYS);
        long pa = produire(a, DATE);
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void conditionEchecAReussiBEstSautee() throws Exception {
        preparer("true", DependencyCondition.ON_FAILURE);
        long pa = produire(a, DATE);
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        assertThat(statut(pa)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
    }

    @Test
    void sourceSansProductionUneDatePasseeSauteB() throws Exception {
        preparer("true", DependencyCondition.ALWAYS);
        long pb = produire(b, PASSE);
        avancerJusquaFin(pb);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
    }

    @Test
    void sourceSansProductionUneDateEnCoursFaitAttendreB() throws Exception {
        preparer("true", DependencyCondition.ALWAYS);
        long pb = produire(b, DATE);
        avancerPendant(300);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.PENDING);
        assertThat(runDe(pb, etapeB).statut()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void sourceSauteeNeSatisfaitQueToujours() throws Exception {
        preparer("true", DependencyCondition.ON_SUCCESS);
        // C dépend de B (ALWAYS) : B est sautée (source en échec), C démarre quand même
        Chain c = chaine(env, "aval");
        ChainStep etapeC = shell(c, "c1", "true");
        liens.save(new ChainLink(b.getId(), c.getId(), DependencyCondition.ALWAYS));
        Chain d = chaine(env, "aval-succes");
        shell(d, "d1", "true");
        liens.save(new ChainLink(b.getId(), d.getId(), DependencyCondition.ON_SUCCESS));
        // on remplace A par une source en échec
        etapeA = null;
        Chain ko = chaine(env, "ko");
        shell(ko, "k1", "exit 1");
        liens.save(new ChainLink(ko.getId(), b.getId(), DependencyCondition.ON_SUCCESS));
        long pk = produire(ko, DATE);
        produire(a, DATE);
        long pb = produire(b, DATE);
        long pc = produire(c, DATE);
        long pd = produire(d, DATE);

        avancerJusquaFin(pc);
        avancerJusquaFin(pd);
        assertThat(statut(pk)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
        assertThat(statut(pc)).as("ALWAYS : une source sautée satisfait").isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(pd)).as("ON_SUCCESS : une source sautée ne satisfait pas").isEqualTo(ProductionStatus.SKIPPED);
        assertThat(runDe(pc, etapeC).statut()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void autreDateNeSatisfaitPas() throws Exception {
        preparer("true", DependencyCondition.ALWAYS);
        long pa = produire(a, DATE.minusDays(1));
        long pb = produire(b, DATE);
        avancerJusquaFin(pa);
        avancerPendant(300);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.PENDING);
    }

    @Test
    void rienNEstEcritDansPostgres() throws Exception {
        preparer("true", DependencyCondition.ON_SUCCESS);
        long avantP = productions.count();
        long avantR = runs.count();
        produire(a, DATE);
        long pb = produire(b, DATE);
        avancerJusquaFin(pb);
        toutEstDansLeMagasin(avantP, avantR);
    }
}
