package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Dernier filet des sous-chaînes à l'exécution (#170) : le graphe est réutilisé pendant {@code graphe-cache-ms} au lieu
 * d'être relu (toutes les étapes SUB_CHAIN de la base) à chaque lancement. Un arc écrit en base sans passer par la
 * conception n'est vu qu'à l'expiration ; l'arc du lancement lui-même est toujours ajouté.
 */
@SpringBootTest
@TestPropertySource(properties = "scheduler.subchain.graphe-cache-ms=600000")
class SousChaineGrapheCacheTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired SousChaineService sousChaines;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;

    @Test
    void leGrapheEstReutiliseEtLArcDuLancementToujoursControle() {
        Environment env = new Environment();
        env.setCode("SCCACHE" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        env = environmentRepository.save(env);
        Chain parent = chaine(env, "parent");
        Chain cible = chaine(env, "cible");

        assertThatCode(() -> sousChaines.verifierALExecution(parent, cible)).doesNotThrowAnyException();

        // cycle écrit directement en base (hors conception) : cible -> parent
        etapeSousChaine(cible, parent);

        // graphe mémorisé : le cycle écrit hors conception n'est pas encore vu
        assertThatCode(() -> sousChaines.verifierALExecution(parent, cible)).doesNotThrowAnyException();
        // l'arc du lancement est toujours ajouté au graphe mémorisé : une chaîne qui se lance elle-même est refusée
        assertThatThrownBy(() -> sousChaines.verifierALExecution(parent, parent)).isInstanceOf(RuntimeException.class);
    }

    private Chain chaine(Environment env, String nom) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName(nom + "-" + env.getCode());
        return chainRepository.save(c);
    }

    private void etapeSousChaine(Chain dans, Chain vers) {
        Job j = new Job();
        j.setChainId(dans.getId());
        j.setName("sc-" + SEQ.incrementAndGet());
        j.setType(JobType.SUB_CHAIN);
        j.setTaskPayload("{\"chainId\":" + vers.getId() + "}");
        j = jobRepository.save(j);
        ChainStep s = new ChainStep();
        s.setChain(dans);
        s.setJob(j);
        s.setName("SC");
        stepRepository.save(s);
    }
}
