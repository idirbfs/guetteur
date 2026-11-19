package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Schéma V8 : version de chaîne, étape retirée, instantanés de versions. */
@SpringBootTest
class ChainVersionSchemaTest {

    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainVersionRepository versionRepository;

    private Chain nouvelleChaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName("Schéma V8");
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        return chainRepository.save(chain);
    }

    @Test
    void chaineNeuveAVersionZero() {
        Chain chain = nouvelleChaine("SCHEMA-V0");
        assertThat(chainRepository.findById(chain.getId()).orElseThrow().getVersion()).isEqualTo(0L);
    }

    @Test
    void etapeNonRetireeParDefaut() {
        Chain chain = nouvelleChaine("SCHEMA-RET");
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, chain.getApplication()));
        job.setName("job-schema");
        job.setType(JobType.SHELL);
        job = jobRepository.save(job);
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName("etape");
        step = stepRepository.save(step);
        assertThat(stepRepository.findById(step.getId()).orElseThrow().isRetired()).isFalse();
    }

    @Test
    void instantaneSEnregistreEtSeRelit() {
        Chain chain = nouvelleChaine("SCHEMA-SNAP");
        versionRepository.save(new ChainVersion(chain.getId(), 1L, "{\"steps\":[]}", "alice", "première", "PUBLISHED", Instant.now()));
        versionRepository.save(new ChainVersion(chain.getId(), 2L, "{\"steps\":[1]}", "bob", null, "PUBLISHED", Instant.now()));

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId());
        assertThat(versions).extracting(ChainVersion::getNumero).containsExactly(2L, 1L);
        assertThat(versions.get(1).getSnapshot()).isEqualTo("{\"steps\":[]}");
        assertThat(versions.get(1).getStatus()).isEqualTo("PUBLISHED");
        assertThat(versions.get(1).getWho()).isEqualTo("alice");
    }
}
