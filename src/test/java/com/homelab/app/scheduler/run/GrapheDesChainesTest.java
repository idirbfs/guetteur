package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cache du graphe des dépendances (#158) : une chaîne inchangée n'est relue qu'une fois ; un bump de version (toute
 * écriture de conception) la fait relire ; une chaîne absente du cache est lue sans relire les autres.
 */
@SpringBootTest
class GrapheDesChainesTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired GrapheDesChaines graphe;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired JobRepository jobRepository;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactions;

    @BeforeEach
    void viderLeCache() {
        graphe.vider();
    }

    @Test
    void une_chaine_inchangee_n_est_lue_qu_une_fois() {
        Chain c = chaine(3);
        long avant = graphe.lecturesEnBase();

        List<DependanceLegere> premiere = graphe.dependancesDesChaines(Set.of(c.getId()));
        List<DependanceLegere> seconde = graphe.dependancesDesChaines(Set.of(c.getId()));

        assertThat(premiere).hasSize(2);
        assertThat(seconde).containsExactlyInAnyOrderElementsOf(premiere);
        assertThat(graphe.lecturesEnBase() - avant).isEqualTo(1);
    }

    @Test
    void un_bump_de_version_fait_relire_le_graphe() {
        Chain c = chaine(2);
        assertThat(graphe.dependancesDesChaines(Set.of(c.getId()))).hasSize(1);

        // nouvelle dépendance E0 -> E2 puis bump, comme le font les écrans de conception
        ChainStep e2 = etape(c, jobDe(c), "E2");
        List<ChainStep> etapes = chainStepRepository.findByChainIdOrderByOrderHintAscNameAsc(c.getId());
        lien(e2, etapes.stream().filter(s -> s.getName().equals("E0")).findFirst().orElseThrow());
        transactions.executeWithoutResult(tx -> chainRepository.bumpVersion(c.getId()));
        long avant = graphe.lecturesEnBase();

        List<DependanceLegere> apres = graphe.dependancesDesChaines(Set.of(c.getId()));

        assertThat(apres).hasSize(2);
        assertThat(apres).anyMatch(d -> d.etapeId().equals(e2.getId()));
        assertThat(graphe.lecturesEnBase() - avant).isEqualTo(1);
    }

    @Test
    void seules_les_chaines_absentes_sont_lues_et_une_chaine_sans_dependance_est_memorisee() {
        Chain a = chaine(3);
        Chain b = chaine(1);
        graphe.dependancesDesChaines(Set.of(a.getId()));
        long avant = graphe.lecturesEnBase();

        List<DependanceLegere> deux = graphe.dependancesDesChaines(Set.of(a.getId(), b.getId()));
        assertThat(deux).hasSize(2).allMatch(d -> d.chaineId().equals(a.getId()));
        assertThat(graphe.lecturesEnBase() - avant).isEqualTo(1);

        graphe.dependancesDesChaines(Set.of(a.getId(), b.getId()));
        assertThat(graphe.lecturesEnBase() - avant).isEqualTo(1);
    }

    private Chain chaine(int n) {
        String code = "GRAPHE-" + SEQUENCE.incrementAndGet();
        Environment env = new Environment();
        env.setCode(code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        List<ChainStep> etapes = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            etapes.add(etape(chain, job, "E" + i));
            if (i > 0) {
                lien(etapes.get(i), etapes.get(i - 1));
            }
        }
        return chain;
    }

    private Job jobDe(Chain c) {
        return jobRepository.findAll().stream().filter(j -> c.getId().equals(j.getChainId())).findFirst().orElseThrow();
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        return chainStepRepository.save(s);
    }

    private void lien(ChainStep etape, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(etape);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependencyRepository.save(d);
    }
}
