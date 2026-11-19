package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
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
    @Autowired com.homelab.app.repository.ChainRepository chainRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired VersionSecuriteRepository versionRepository;
    @Autowired TransactionTemplate tx;

    @org.junit.jupiter.api.AfterEach
    void nettoyer() {
        // base H2 partagée entre contextes : ne pas laisser d'objets qui gêneraient d'autres tests
        chainRepository.findAll().stream().filter(c -> c.getName().startsWith("cd-")).forEach(chainRepository::delete);
        environmentRepository.findAll().stream().filter(e -> e.getCode().startsWith("CD")).forEach(environmentRepository::delete);
        applicationRepository.findAll().stream().filter(a -> Set.of("CDFIN", "NEW", "VERS").contains(a.getCode()))
                .forEach(applicationRepository::delete);
    }

    private static long nombreDroits(java.util.function.Predicate<TypeDroit> typeRetenu, boolean seulementLecture) {
        return java.util.Arrays.stream(TypeDroit.values()).filter(typeRetenu)
                .mapToLong(t -> t.actions().stream().filter(a -> !seulementLecture || a == ActionDroit.READ).count()).sum();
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
    void reconcilierCreeLesDroitsDesEnvironnementsEtApplicationsExistants() {
        Environment env = environmentRepository.save(new Environment("CDENV"));
        Application regroupement = new Application();
        regroupement.setCode("CDFIN");
        regroupement.setName("Finance");
        Chain chaine = new Chain();
        chaine.setApplication(applicationRepository.save(regroupement)); // colonne encore obligatoire, sans effet sur les droits
        chaine.setName("cd-chaine");
        chaine.setEnvironment(env);
        Chain c = chainRepository.save(chaine);
        String app = "APP:" + c.getId();

        catalogue.reconcilier();

        long pourApp = nombreDroits(TypeDroit::pourApplication, false);
        long pourEnv = nombreDroits(TypeDroit::pourEnvironnement, false);
        assertThat(droitsDe(app)).hasSize((int) pourApp);
        assertThat(droitsDe(app).stream().map(d -> d.codeDroit().code()))
                .contains(app + ":CHAINE:READ", app + ":CHAINE:WRITE", app + ":PRODUCTION:EXECUTE", app + ":PLANNING:READ", app + ":MEP:EXECUTE")
                .doesNotContain(app + ":PLANNING:WRITE", app + ":AUDIT:WRITE", app + ":CONNEXION:READ");
        assertThat(droitsDe("ENV:CDENV")).hasSize((int) pourEnv);
        assertThat(droitsDe("GLOBAL")).hasSize(8);
        assertThat(codesDuProfil("ADMIN", app)).hasSize((int) pourApp);
        assertThat(codesDuProfil("ADMIN", "ENV:CDENV")).hasSize((int) pourEnv);
        assertThat(codesDuProfil("LECTURE_GLOBALE", app)).hasSize((int) nombreDroits(TypeDroit::pourApplication, true))
                .allMatch(code -> code.endsWith(":READ"));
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
    void lAncienRegroupementNeCreePlusAucunDroit() throws Exception {
        long avant = droitRepository.count();
        mockMvc.perform(post("/api/applications").contentType("application/json")
                        .content("{\"code\":\"NEW\",\"name\":\"Nouvelle\"}"))
                .andExpect(status().isOk());

        assertThat(droitRepository.count()).isEqualTo(avant);
        assertThat(droitsDe("NEW")).isEmpty();
        catalogue.reconcilier();
        assertThat(droitsDe("NEW")).isEmpty();
    }

    @Test
    void creationEtSuppressionDEnvironnementParApiTiennentLeCatalogueEtLaVersion() throws Exception {
        long avant = versionRepository.lire();
        String id = mockMvc.perform(post("/api/environments").contentType("application/json")
                        .content("{\"code\":\"CDVERS\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").exists())
                .andReturn().getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1");

        assertThat(versionRepository.lire()).isGreaterThan(avant);
        assertThat(droitsDe("ENV:CDVERS")).hasSize((int) nombreDroits(TypeDroit::pourEnvironnement, false));
        assertThat(codesDuProfil("ADMIN", "ENV:CDVERS")).contains("ENV:CDVERS:JOB:WRITE", "ENV:CDVERS:PRODUCTION:EXECUTE");
        assertThat(codesDuProfil("LECTURE_GLOBALE", "ENV:CDVERS")).contains("ENV:CDVERS:JOB:READ").doesNotContain("ENV:CDVERS:JOB:WRITE");
        long apresCreation = versionRepository.lire();

        mockMvc.perform(delete("/api/environments/" + id)).andExpect(status().isOk());

        assertThat(versionRepository.lire()).isGreaterThan(apresCreation);
        assertThat(droitsDe("ENV:CDVERS")).isEmpty();
        assertThat(codesDuProfil("ADMIN", "ENV:CDVERS")).isEmpty();
    }
}
