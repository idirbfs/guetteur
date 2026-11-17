package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDraft;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.EnvironmentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Liste des brouillons de l'auteur ({@code GET /brouillons}) : résumé, version publiée, tri, isolement par auteur. */
class BrouillonsApiTest extends SubChainTestBase {

    private static final AtomicInteger N = new AtomicInteger();

    @Autowired MockMvc mvc;
    @Autowired ChainDraftRepository drafts;
    @Autowired EnvironmentRepository environnements;
    @Autowired TransactionTemplate tx;

    private String sel() {
        return "BA" + N.incrementAndGet() + (System.nanoTime() % 100000);
    }

    private void deposer(Chain c, String auteur, long baseVersion, String etat) throws Exception {
        mvc.perform(put("/api/v1/chains/" + c.getId() + "/draft").header("X-Operator", auteur)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseVersion\":" + baseVersion + ",\"state\":" + etat + "}")).andExpect(status().isOk());
    }

    private ResultActions lister(String auteur) throws Exception {
        return mvc.perform(get("/api/v1/brouillons").header("X-Operator", auteur));
    }

    @Test
    void resumeCompteAjoutsSuppressionsLiensEtDeclencheurs() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        ChainStep garde = shell(c, "garde", "true");
        ChainStep supprimee = shell(c, "supprimee", "true");
        ChainStep retiree = shell(c, "retiree", "true");
        retiree.setRetired(true);
        stepRepository.save(retiree);
        String etat = "{\"steps\":[{\"id\":" + garde.getId() + ",\"ref\":\"a\"},{\"ref\":\"n1\"},{\"ref\":\"n2\"}],"
                + "\"edges\":[{\"from\":\"a\",\"to\":\"n1\"},{\"from\":\"n1\",\"to\":\"n2\"},{\"from\":\"a\",\"to\":\"n2\"}],"
                + "\"triggers\":[{\"type\":\"MANUAL\"}]}";
        deposer(c, "res-" + s, 0, etat);
        assertThat(supprimee.getId()).isNotNull();

        lister("res-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].chainId").value(c.getId()))
                .andExpect(jsonPath("$[0].chainName").value("c" + s))
                .andExpect(jsonPath("$[0].resume.etapesAjoutees").value(2))
                .andExpect(jsonPath("$[0].resume.etapesSupprimees").value(1))
                .andExpect(jsonPath("$[0].resume.liens").value(3))
                .andExpect(jsonPath("$[0].resume.declencheurs").value(1));
    }

    @Test
    void declencheursAbsentsValentZero() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        deposer(c, "zero-" + s, 0, "{\"steps\":[],\"edges\":[]}");
        lister("zero-" + s).andExpect(jsonPath("$[0].resume.declencheurs").value(0))
                .andExpect(jsonPath("$[0].resume.liens").value(0));
    }

    @Test
    void versionPublieeEstLaVersionCouranteDeLaChaine() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        deposer(c, "ver-" + s, 0, "{\"steps\":[],\"edges\":[]}");
        long courante = chainRepository.currentVersion(c.getId());
        lister("ver-" + s).andExpect(jsonPath("$[0].baseVersion").value(0))
                .andExpect(jsonPath("$[0].versionPubliee").value(courante));
        tx.executeWithoutResult(st -> chainRepository.bumpVersion(c.getId()));
        lister("ver-" + s).andExpect(jsonPath("$[0].baseVersion").value(0))
                .andExpect(jsonPath("$[0].versionPubliee").value(courante + 1));
    }

    @Test
    void triParDateDEnregistrementDecroissante() throws Exception {
        String s = sel();
        Chain ancien = chain(app("A" + s), "ancien" + s);
        Chain recent = chain(app("B" + s), "recent" + s);
        deposer(ancien, "tri-" + s, 0, "{}");
        deposer(recent, "tri-" + s, 0, "{}");
        for (ChainDraft d : drafts.deLAuteur("tri-" + s)) {
            d.setSavedAt(d.getChainId().equals(ancien.getId()) ? Instant.parse("2026-01-01T00:00:00Z")
                    : Instant.parse("2026-06-01T00:00:00Z"));
            drafts.save(d);
        }
        lister("tri-" + s).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].chainId").value(recent.getId()))
                .andExpect(jsonPath("$[1].chainId").value(ancien.getId()));
    }

    @Test
    void contenuIllisibleDonneUnResumeNulEtGardeLaLigne() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        shell(c, "e", "true");
        ChainDraft d = new ChainDraft(c.getId(), "ill-" + s);
        d.setBaseVersion(0L);
        d.setContent("{ceci n'est pas du json");
        d.setSavedAt(Instant.now());
        drafts.save(d);
        lister("ill-" + s).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].chainId").value(c.getId()))
                .andExpect(jsonPath("$[0].resume.etapesAjoutees").value(0))
                .andExpect(jsonPath("$[0].resume.etapesSupprimees").value(0))
                .andExpect(jsonPath("$[0].resume.liens").value(0))
                .andExpect(jsonPath("$[0].resume.declencheurs").value(0));
    }

    @Test
    void contenuSansTableauStepsDonneUnResumeNul() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        shell(c, "e", "true");
        int i = 0;
        for (String contenu : new String[] {"", "[]", "123", "{}", "{\"steps\":5}"}) {
            String auteur = "nul" + (i++) + "-" + s;
            ChainDraft d = new ChainDraft(c.getId(), auteur);
            d.setBaseVersion(0L);
            d.setContent(contenu);
            d.setSavedAt(Instant.now());
            drafts.save(d);
            lister(auteur).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].resume.etapesSupprimees").value(0))
                    .andExpect(jsonPath("$[0].resume.etapesAjoutees").value(0));
        }
    }

    @Test
    void jamaisLesBrouillonsDUnAutreAuteur() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        deposer(c, "alice-" + s, 0, "{}");
        deposer(c, "bob-" + s, 1, "{}");
        lister("alice-" + s).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].baseVersion").value(0));
        lister("bob-" + s).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].baseVersion").value(1));
        lister("personne-" + s).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void aucunContenuNiPayloadDansLaReponse() throws Exception {
        String s = sel();
        Chain c = chain(app("A" + s), "c" + s);
        deposer(c, "fuite-" + s, 0, "{\"steps\":[{\"ref\":\"n\",\"job\":{\"fields\":{\"taskPayload\":\"SECRET-" + s + "\"}}}],\"edges\":[]}");
        String corps = lister("fuite-" + s).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(corps).doesNotContain("state").doesNotContain("taskPayload").doesNotContain("SECRET-" + s)
                .doesNotContain("content");
    }

    @Test
    void environmentCodeEstCelleDeLEnvironnementDeLaChaine() throws Exception {
        String s = sel();
        Environment env = environnements.save(new Environment("E" + s));
        Chain c = chain(app("A" + s), "c" + s);
        c.setEnvironment(env);
        chainRepository.save(c);
        deposer(c, "env-" + s, 0, "{}");
        lister("env-" + s).andExpect(jsonPath("$[0].environmentCode").value("E" + s));
    }
}
