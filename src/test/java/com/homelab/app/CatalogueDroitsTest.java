package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.securite.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Le catalogue des droits suit les applications et alimente les profils système. */
@SpringBootTest
@AutoConfigureMockMvc
class CatalogueDroitsTest {

    @Autowired MockMvc mockMvc;
    @Autowired CatalogueDroits catalogue;
    @Autowired DroitRepository droitRepository;
    @Autowired ProfilRepository profilRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired VersionSecuriteRepository versionRepository;
    @Autowired TransactionTemplate tx;

    @org.junit.jupiter.api.AfterEach
    void nettoyer() {
        // base H2 partagée entre contextes : ne pas laisser d'applications qui gêneraient d'autres tests
        applicationRepository.findAll().stream()
                .filter(a -> Set.of("CDFIN", "NEW", "VERS").contains(a.getCode()))
                .forEach(applicationRepository::delete);
    }

    private Set<String> codesDuProfil(String profil, String portee) {
        return tx.execute(s -> profilRepository.findByCode(profil).orElseThrow().getDroits().stream()
                .filter(d -> d.getPortee().equals(portee))
                .map(d -> d.codeDroit().code()).collect(Collectors.toSet()));
    }

    private List<Droit> droitsDe(String portee) {
        return droitRepository.findAll().stream().filter(d -> d.getPortee().equals(portee)).toList();
    }

    @Test
    void reconcilierCreeLesDroitsDesApplicationsExistantes() {
        Application app = new Application();
        app.setCode("CDFIN");
        app.setName("Finance");
        applicationRepository.save(app);

        catalogue.reconcilier();

        assertThat(droitsDe("CDFIN")).hasSize(19);
        assertThat(droitsDe("CDFIN").stream().map(d -> d.codeDroit().code()))
                .contains("CDFIN:CHAINE:READ", "CDFIN:CHAINE:WRITE", "CDFIN:PRODUCTION:EXECUTE", "CDFIN:PLANNING:READ", "CDFIN:AUDIT:READ")
                .doesNotContain("CDFIN:PLANNING:WRITE", "CDFIN:AUDIT:WRITE", "CDFIN:PRODUCTION:WRITE");
        assertThat(droitsDe("GLOBAL")).hasSize(8);
        assertThat(codesDuProfil("ADMIN", "CDFIN")).hasSize(19);
        assertThat(codesDuProfil("LECTURE_GLOBALE", "CDFIN")).hasSize(10).allMatch(c -> c.endsWith(":READ"));
        assertThat(codesDuProfil("ADMIN", "GLOBAL")).hasSize(8);
        assertThat(codesDuProfil("LECTURE_GLOBALE", "GLOBAL")).hasSize(4);
    }

    @Test
    void reconcilierEstIdempotent() {
        catalogue.reconcilier();
        long avant = droitRepository.count();
        long version = versionRepository.lire();

        catalogue.reconcilier();

        assertThat(droitRepository.count()).isEqualTo(avant);
        assertThat(catalogue.catalogue()).hasSize((int) avant);
        assertThat(versionRepository.lire()).as("rien n'a changé : pas d'invalidation").isEqualTo(version);
    }

    @Test
    void reconcilierRepareUnDroitAbsentDAdmin() {
        catalogue.reconcilier();
        tx.executeWithoutResult(s -> {
            Profil admin = profilRepository.findByCode("ADMIN").orElseThrow();
            admin.getDroits().removeIf(d -> d.getPortee().equals("GLOBAL") && d.getType() == TypeDroit.AGENT);
        });
        assertThat(codesDuProfil("ADMIN", "GLOBAL")).hasSize(6);

        catalogue.reconcilier();

        assertThat(codesDuProfil("ADMIN", "GLOBAL")).hasSize(8);
    }

    @Test
    void creationDApplicationParApiAlimenteAdmin() throws Exception {
        mockMvc.perform(post("/api/applications").contentType("application/json")
                        .content("{\"code\":\"NEW\",\"name\":\"Nouvelle\"}"))
                .andExpect(status().isOk());

        assertThat(codesDuProfil("ADMIN", "NEW")).contains("NEW:JOB:WRITE", "NEW:PRODUCTION:EXECUTE").hasSize(19);
        assertThat(codesDuProfil("LECTURE_GLOBALE", "NEW")).contains("NEW:JOB:READ").doesNotContain("NEW:JOB:WRITE");
    }

    @Test
    void suppressionDApplicationRetireSesDroits() throws Exception {
        String id = mockMvc.perform(post("/api/applications").contentType("application/json")
                        .content("{\"code\":\"TMPDEL\",\"name\":\"A supprimer\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").exists())
                .andReturn().getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1");
        assertThat(droitsDe("TMPDEL")).hasSize(19);
        long avant = versionRepository.lire();

        mockMvc.perform(delete("/api/applications/" + id)).andExpect(status().isOk());

        assertThat(versionRepository.lire()).isGreaterThan(avant);
        assertThat(droitsDe("TMPDEL")).isEmpty();
        assertThat(codesDuProfil("ADMIN", "TMPDEL")).isEmpty();
    }

    @Test
    void versionIncrementee() throws Exception {
        long avant = versionRepository.lire();

        mockMvc.perform(post("/api/applications").contentType("application/json")
                        .content("{\"code\":\"VERS\",\"name\":\"Version\"}"))
                .andExpect(status().isOk());

        assertThat(versionRepository.lire()).isGreaterThan(avant);
    }
}
