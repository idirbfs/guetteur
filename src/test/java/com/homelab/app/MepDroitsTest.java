package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.Droit;
import com.homelab.app.securite.DroitRepository;
import com.homelab.app.securite.Profil;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.TypeDroit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sécurité activée : le droit MEP (mise en production) sépare publier de proposer. */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class MepDroitsTest extends SubChainTestBase {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired DroitRepository droits;
    @Autowired ProfilRepository profils;
    @Autowired CatalogueDroits catalogue;
    @Autowired TransactionTemplate tx;

    private RequestPostProcessor utilisateur(String sujet, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(sujet, codes);
    }

    private ResultActions publier(RequestPostProcessor jeton, Chain c, Long proposalId) throws Exception {
        var req = put("/api/v1/chains/" + c.getId() + "/design").with(jeton)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", chainRepository.currentVersion(c.getId()),
                        "steps", List.of(), "dependencies", List.of())));
        return mvc.perform(proposalId == null ? req : req.param("proposalId", String.valueOf(proposalId)));
    }

    private ResultActions proposer(RequestPostProcessor jeton, Chain c) throws Exception {
        return mvc.perform(post("/api/v1/chains/" + c.getId() + "/proposals").with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseVersion\":" + chainRepository.currentVersion(c.getId()) + ",\"comment\":\"prête\",\"state\":{\"steps\":[]}}"));
    }

    @Test
    void publierExigeMepEnPlusDeChaineWrite() throws Exception {
        Application a = app("MEP-A");
        Chain c = chain(a, "c");
        long avant = chainRepository.currentVersion(c.getId());
        RequestPostProcessor editeur = utilisateur("mep-ed", "MEP-A:CHAINE:WRITE", "MEP-A:CHAINE:READ");
        publier(editeur, c, null).andExpect(status().isForbidden()).andExpect(content().string(containsString("MEP-A:MEP:EXECUTE")));
        assertThat(chainRepository.currentVersion(c.getId())).isEqualTo(avant);

        RequestPostProcessor mep = utilisateur("mep-ok", "MEP-A:CHAINE:WRITE", "MEP-A:MEP:EXECUTE");
        publier(mep, c, null).andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(c.getId())).isEqualTo(avant + 1);
    }

    @Test
    void mepSansChaineWriteNePublieToujoursPas() throws Exception {
        Chain c = chain(app("MEP-B"), "c");
        publier(utilisateur("mep-seul", "MEP-B:MEP:EXECUTE"), c, null).andExpect(status().isForbidden());
    }

    @Test
    void proposerSeulementAvecChaineWrite_etVisibiliteParMep() throws Exception {
        Application a = app("MEP-C");
        Application b = app("MEP-D");
        Chain c = chain(a, "c");
        Chain autre = chain(b, "autre");
        RequestPostProcessor alice = utilisateur("mep-alice", "MEP-C:CHAINE:WRITE");
        RequestPostProcessor bob = utilisateur("mep-bob", "MEP-C:CHAINE:WRITE");
        RequestPostProcessor chef = utilisateur("mep-chef", "MEP-C:MEP:EXECUTE", "MEP-C:CHAINE:READ");
        RequestPostProcessor lecteur = utilisateur("mep-lecteur", "MEP-C:CHAINE:READ");

        proposer(lecteur, c).andExpect(status().isForbidden());
        proposer(alice, autre).andExpect(status().isForbidden());
        proposer(alice, c).andExpect(status().isCreated()).andExpect(jsonPath("$.author").value("mep-alice"));

        // bob (éditeur sans MEP) ne voit pas la proposition d'alice ; alice la voit ; le titulaire de MEP aussi
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/proposals").with(bob)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/proposals").with(alice)).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/proposals").with(chef)).andExpect(jsonPath("$.length()").value(1));
        // « à publier » : seulement pour les applications où l'on a MEP
        mvc.perform(get("/api/v1/proposals").with(chef)).andExpect(jsonPath("$[?(@.applicationCode=='MEP-C')]").exists());
        mvc.perform(get("/api/v1/proposals").with(bob)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void refuserEtPublierDepuisUnePropositionExigentMep() throws Exception {
        Application a = app("MEP-E");
        Chain c = chain(a, "c");
        RequestPostProcessor alice = utilisateur("mep-alice2", "MEP-E:CHAINE:WRITE");
        RequestPostProcessor chef = utilisateur("mep-chef2", "MEP-E:MEP:EXECUTE", "MEP-E:CHAINE:WRITE");
        long id = json.readTree(proposer(alice, c).andReturn().getResponse().getContentAsString()).get("id").asLong();

        mvc.perform(post("/api/v1/proposals/" + id + "/reject").with(alice).contentType(MediaType.APPLICATION_JSON)
                .content("{\"comment\":\"non\"}")).andExpect(status().isForbidden());
        publier(alice, c, id).andExpect(status().isForbidden());
        // un titulaire de MEP qui n'a pas proposé voit, refuse
        mvc.perform(get("/api/v1/proposals/" + id).with(chef)).andExpect(status().isOk());
        publier(chef, c, id).andExpect(status().isOk());
        mvc.perform(get("/api/v1/proposals/" + id).with(alice)).andExpect(jsonPath("$.status").value("PUBLISHED"));
    }

    @Test
    void uneAutrePersonneSansMepNeVoitPasLaProposition() throws Exception {
        Chain c = chain(app("MEP-F"), "c");
        RequestPostProcessor alice = utilisateur("mep-alice3", "MEP-F:CHAINE:WRITE");
        RequestPostProcessor bob = utilisateur("mep-bob3", "MEP-F:CHAINE:WRITE");
        long id = json.readTree(proposer(alice, c).andReturn().getResponse().getContentAsString()).get("id").asLong();
        mvc.perform(get("/api/v1/proposals/" + id).with(bob)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/proposals/" + id + "/withdraw").with(bob)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/proposals/" + id + "/withdraw").with(alice)).andExpect(status().isOk());
    }

    /** Mise en place du droit : les profils qui peuvent déjà modifier les chaînes d'une application reçoivent MEP, une seule fois. */
    @Test
    void retroattributionAuxProfilsQuiEcrivent() throws Exception {
        Application a = app("MEP-G");
        chain(a, "c");
        utilisateur("mep-ecrit", "MEP-G:CHAINE:WRITE");
        utilisateur("mep-lit", "MEP-G:CHAINE:READ");
        // l'état d'avant MEP : droits MEP de l'application absents du catalogue et des profils
        tx.executeWithoutResult(s -> {
            List<Droit> mep = droits.findAll().stream().filter(d -> d.getType() == TypeDroit.MEP && d.getApplication() != null
                    && d.getApplication().getCode().equals("MEP-G")).toList();
            for (Profil p : profils.findAll()) {
                p.getDroits().removeAll(mep);
            }
            profils.flush();
            droits.deleteAll(mep);
        });
        catalogue.reconcilier();
        tx.executeWithoutResult(s -> {
            boolean ecritAMep = profils.findByCode("T-mep-ecrit").orElseThrow().getDroits().stream()
                    .anyMatch(d -> d.getType() == TypeDroit.MEP && d.getAction() == ActionDroit.EXECUTE
                            && d.getApplication() != null && d.getApplication().getCode().equals("MEP-G"));
            boolean litAMep = profils.findByCode("T-mep-lit").orElseThrow().getDroits().stream()
                    .anyMatch(d -> d.getType() == TypeDroit.MEP);
            assertThat(ecritAMep).as("le profil qui écrit les chaînes reçoit MEP").isTrue();
            assertThat(litAMep).as("le profil en lecture seule n'en reçoit pas").isFalse();
        });
    }
}
