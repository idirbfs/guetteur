package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.ChainRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Brouillon de conception enregistré en base, par chaîne et par utilisateur. */
@SpringBootTest
@AutoConfigureMockMvc
class BrouillonServeurTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainDraftRepository drafts;

    private Chain chaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("c-" + code);
        return chainRepository.save(c);
    }

    private ResultActions envoyer(Chain c, String who, String corps) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + c.getId() + "/draft").header("X-Operator", who)
                .contentType(MediaType.APPLICATION_JSON).content(corps));
    }

    private ResultActions lire(Chain c, String who) throws Exception {
        return mvc.perform(get("/api/v1/chains/" + c.getId() + "/draft").header("X-Operator", who));
    }

    @Test
    void absentEstUn204() throws Exception {
        lire(chaine("BR-VIDE"), "alice").andExpect(status().isNoContent());
    }

    @Test
    void enregistreRelitEtRemplace() throws Exception {
        Chain c = chaine("BR-RT");
        envoyer(c, "alice", "{\"baseVersion\":3,\"state\":{\"steps\":[],\"edges\":[],\"nextNew\":1}}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.baseVersion").value(3));
        lire(c, "alice").andExpect(status().isOk())
                .andExpect(jsonPath("$.baseVersion").value(3))
                .andExpect(jsonPath("$.state.nextNew").value(1))
                .andExpect(jsonPath("$.savedAt").exists());
        envoyer(c, "alice", "{\"baseVersion\":4,\"state\":{\"steps\":[],\"edges\":[],\"nextNew\":7}}").andExpect(status().isOk());
        lire(c, "alice").andExpect(jsonPath("$.baseVersion").value(4)).andExpect(jsonPath("$.state.nextNew").value(7));
        assertThat(drafts.findAll().stream().filter(d -> d.getChainId().equals(c.getId()))).hasSize(1);
    }

    @Test
    void unBrouillonParUtilisateur() throws Exception {
        Chain c = chaine("BR-USERS");
        envoyer(c, "alice", "{\"baseVersion\":1,\"state\":{\"a\":1}}").andExpect(status().isOk());
        envoyer(c, "bob", "{\"baseVersion\":2,\"state\":{\"b\":2}}").andExpect(status().isOk());
        lire(c, "alice").andExpect(jsonPath("$.state.a").value(1));
        lire(c, "bob").andExpect(jsonPath("$.state.b").value(2));
        mvc.perform(delete("/api/v1/chains/" + c.getId() + "/draft").header("X-Operator", "alice")).andExpect(status().isNoContent());
        lire(c, "alice").andExpect(status().isNoContent());
        lire(c, "bob").andExpect(status().isOk());
    }

    @Test
    void neModifiePasLaVersionDeLaChaine() throws Exception {
        Chain c = chaine("BR-VERSION");
        long avant = chainRepository.findById(c.getId()).orElseThrow().getVersion();
        envoyer(c, "alice", "{\"baseVersion\":0,\"state\":{}}").andExpect(status().isOk());
        assertThat(chainRepository.findById(c.getId()).orElseThrow().getVersion()).isEqualTo(avant);
    }

    @Test
    void refuseUnCorpsInvalide() throws Exception {
        Chain c = chaine("BR-KO");
        envoyer(c, "alice", "{\"state\":{}}").andExpect(status().isBadRequest());
        envoyer(c, "alice", "{\"baseVersion\":-1,\"state\":{}}").andExpect(status().isBadRequest());
        envoyer(c, "alice", "{\"baseVersion\":1,\"state\":[1,2]}").andExpect(status().isBadRequest());
        envoyer(c, "alice", "{\"baseVersion\":1}").andExpect(status().isBadRequest());
        String gros = "{\"baseVersion\":1,\"state\":{\"x\":\"" + "a".repeat(2_100_000) + "\"}}";
        envoyer(c, "alice", gros).andExpect(status().isBadRequest());
    }

    @Test
    void chaineInconnue() throws Exception {
        mvc.perform(get("/api/v1/chains/999999/draft")).andExpect(status().isNotFound());
    }

    @Test
    void supprimeAvecLaChaine() throws Exception {
        Chain c = chaine("BR-CASCADE");
        envoyer(c, "alice", "{\"baseVersion\":1,\"state\":{}}").andExpect(status().isOk());
        chainRepository.deleteById(c.getId());
        chainRepository.flush();
        assertThat(drafts.findAll().stream().filter(d -> d.getChainId().equals(c.getId()))).isEmpty();
    }

    @Test
    void listeMesBrouillonsDeToutesLesChaines() throws Exception {
        Chain a = chaine("BR-L1");
        Chain b = chaine("BR-L2");
        envoyer(a, "liste-alice", "{\"baseVersion\":0,\"state\":{}}").andExpect(status().isOk());
        envoyer(b, "liste-alice", "{\"baseVersion\":0,\"state\":{}}").andExpect(status().isOk());
        envoyer(a, "liste-bob", "{\"baseVersion\":0,\"state\":{}}").andExpect(status().isOk());
        mvc.perform(get("/api/v1/drafts").header("X-Operator", "liste-alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.chainName=='c-BR-L1')].applicationCode").value("BR-L1"))
                .andExpect(jsonPath("$[0].savedAt").exists()).andExpect(jsonPath("$[0].state").doesNotExist());
        mvc.perform(get("/api/v1/drafts").header("X-Operator", "liste-bob")).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/v1/drafts").header("X-Operator", "liste-personne")).andExpect(jsonPath("$.length()").value(0));
    }
}
