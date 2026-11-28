package com.homelab.app;

import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.scheduler.limites.LimitesProductions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.homelab.app.scheduler.AuditService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des limites de productions simultanées (#256), sécurité activée. */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class LimitesProductionsApiTest extends SubChainTestBase {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired LimitesProductions limites;
    @MockitoSpyBean AuditService auditSpy;

    @AfterEach
    void remettreLeGlobal() {
        limites.fixerGlobal(1);
    }

    private RequestPostProcessor utilisateur(String sujet, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(sujet, codes);
    }

    private RequestPostProcessor admin(String sujet) {
        return utilisateur(sujet, "GLOBAL:ADMINISTRATION:READ", "GLOBAL:ADMINISTRATION:WRITE");
    }

    private ResultActions ecrire(String chemin, RequestPostProcessor jeton, String corps) throws Exception {
        return mvc.perform(put("/api/v1/admin/limites/" + chemin).with(jeton).contentType(MediaType.APPLICATION_JSON).content(corps));
    }

    private ResultActions majApp(Chain c, RequestPostProcessor jeton, String valeur) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + c.getId()).with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + c.getName() + "\",\"maxProductionsSimultanees\":" + valeur + "}"));
    }

    private List<AuditLog> audits(String cible) {
        return auditRepository.findAll().stream()
                .filter(l -> "UPDATE_LIMITE_PRODUCTIONS".equals(l.getAction()) && cible.equals(l.getTarget())).toList();
    }

    @Test
    void droitsDAdministrationEtDEcriture() throws Exception {
        Environment e = app("LIM-D");
        Chain c = chain(e, "c");
        RequestPostProcessor sans = utilisateur("lim-sans", "LIM-D:CHAINE:READ");
        RequestPostProcessor lecteur = utilisateur("lim-lec", "GLOBAL:ADMINISTRATION:READ");
        mvc.perform(get("/api/v1/admin/limites").with(sans)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/limites").with(lecteur)).andExpect(status().isOk());
        ecrire("global", lecteur, "{\"plafond\":3}").andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/admin/limites/applications/" + c.getId()).with(lecteur)).andExpect(status().isForbidden());
        // la valeur de l'application exige CHAINE:WRITE
        majApp(c, utilisateur("lim-lec2", "LIM-D:CHAINE:READ"), "1").andExpect(status().isForbidden());
        majApp(c, utilisateur("lim-ecr", "LIM-D:CHAINE:WRITE", "LIM-D:CHAINE:READ"), "1").andExpect(status().isOk());
    }

    @Test
    void bornesDuPlafond() throws Exception {
        RequestPostProcessor a = admin("lim-b");
        for (String v : new String[]{"0", "-1", "1001"}) {
            ecrire("global", a, "{\"plafond\":" + v + "}").andExpect(status().isBadRequest());
        }
        ecrire("global", a, "{}").andExpect(status().isBadRequest());
        ecrire("global", a, "{\"plafond\":1000}").andExpect(status().isNoContent());
    }

    @Test
    void valeurDeLApplicationBorneeParLePlafondPuisAccepteeApresRelevement() throws Exception {
        Environment e = app("LIM-P");
        Chain c = chain(e, "c");
        RequestPostProcessor a = admin("lim-p");
        RequestPostProcessor ed = utilisateur("lim-p-ed", "LIM-P:CHAINE:WRITE", "LIM-P:CHAINE:READ");
        majApp(c, ed, "0").andExpect(status().isBadRequest());
        majApp(c, ed, "1001").andExpect(status().isBadRequest());
        majApp(c, ed, "3").andExpect(status().isBadRequest()).andExpect(content().string(containsString("plafond")))
                .andExpect(content().string(containsString("1")));
        ecrire("environnements/LIM-P", a, "{\"plafond\":5}").andExpect(status().isNoContent());
        majApp(c, ed, "3").andExpect(status().isOk()).andExpect(jsonPath("$.maxProductionsSimultanees").value(3))
                .andExpect(jsonPath("$.limiteProductions.choisie").value(3))
                .andExpect(jsonPath("$.limiteProductions.plafond").value(5))
                .andExpect(jsonPath("$.limiteProductions.effective").value(3));
        majApp(c, ed, "6").andExpect(status().isBadRequest()).andExpect(content().string(containsString("5")));
        // absent = inchangé
        mvc.perform(put("/api/v1/chains/" + c.getId()).with(ed).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"c\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.maxProductionsSimultanees").value(3));
    }

    @Test
    void retirerUneDerogationRevientAuPlafondSuperieurEtLeGlobalNeSeRetirePas() throws Exception {
        Environment e = app("LIM-R");
        Chain c = chain(e, "c");
        RequestPostProcessor a = admin("lim-r");
        ecrire("global", a, "{\"plafond\":4}").andExpect(status().isNoContent());
        ecrire("environnements/LIM-R", a, "{\"plafond\":6}").andExpect(status().isNoContent());
        ecrire("applications/" + c.getId(), a, "{\"plafond\":8}").andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/chains/" + c.getId()).with(a)).andExpect(status().isForbidden());
        RequestPostProcessor lec = utilisateur("lim-r-l", "LIM-R:CHAINE:READ");
        mvc.perform(get("/api/v1/chains/" + c.getId()).with(lec)).andExpect(jsonPath("$.limiteProductions.plafond").value(8));
        mvc.perform(delete("/api/v1/admin/limites/applications/" + c.getId()).with(a)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/chains/" + c.getId()).with(lec)).andExpect(jsonPath("$.limiteProductions.plafond").value(6));
        mvc.perform(delete("/api/v1/admin/limites/environnements/LIM-R").with(a)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/chains/" + c.getId()).with(lec)).andExpect(jsonPath("$.limiteProductions.plafond").value(4));
        mvc.perform(delete("/api/v1/admin/limites/global").with(a)).andExpect(status().is4xxClientError());
        mvc.perform(delete("/api/v1/admin/limites/environnements/INCONNU-X").with(a)).andExpect(status().isNotFound());
        ecrire("environnements/INCONNU-X", a, "{\"plafond\":2}").andExpect(status().isNotFound());
    }

    @Test
    void lectureGlobaleEtListeDesChaines() throws Exception {
        Environment e = app("LIM-L");
        Chain c = chain(e, "c");
        RequestPostProcessor a = admin("lim-l");
        ecrire("global", a, "{\"plafond\":2}").andExpect(status().isNoContent());
        ecrire("environnements/LIM-L", a, "{\"plafond\":3}").andExpect(status().isNoContent());
        ecrire("applications/" + c.getId(), a, "{\"plafond\":4}").andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/admin/limites").with(a)).andExpect(status().isOk())
                .andExpect(jsonPath("$.global").value(2))
                .andExpect(jsonPath("$.environnements[?(@.code=='LIM-L')].plafond").value(3))
                .andExpect(jsonPath("$.applications[?(@.id==" + c.getId() + ")].nom").value("c"))
                .andExpect(jsonPath("$.applications[?(@.id==" + c.getId() + ")].plafond").value(4));
        RequestPostProcessor lec = utilisateur("lim-l-l", "LIM-L:CHAINE:READ");
        mvc.perform(get("/api/v1/chains?environmentId=" + e.getId()).with(lec)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].limiteProductions.choisie").value(1))
                .andExpect(jsonPath("$[0].limiteProductions.plafond").value(4))
                .andExpect(jsonPath("$[0].limiteProductions.effective").value(1));
        mvc.perform(get("/api/v1/chains").with(lec)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].limiteProductions").exists());
    }

    @Test
    void auditAncienneEtNouvelleValeurSansBumpDeVersion() throws Exception {
        Environment e = app("LIM-A");
        Chain c = chain(e, "c");
        RequestPostProcessor a = admin("lim-a");
        RequestPostProcessor ed = utilisateur("lim-a-ed", "LIM-A:CHAINE:WRITE", "LIM-A:CHAINE:READ");
        ecrire("global", a, "{\"plafond\":7}").andExpect(status().isNoContent());
        assertThat(audits("global")).hasSize(1);
        assertThat(audits("global").get(0).getDetails()).contains("1").contains("7");
        ecrire("environnements/LIM-A", a, "{\"plafond\":5}").andExpect(status().isNoContent());
        List<AuditLog> env = audits("environment " + e.getId());
        assertThat(env).hasSize(1);
        assertThat(env.get(0).getDetails()).contains("aucun").contains("5");
        long avant = chainRepository.currentVersion(c.getId());
        majApp(c, ed, "3").andExpect(status().isOk());
        majApp(c, ed, "4").andExpect(status().isOk());
        List<AuditLog> app = audits("chain " + c.getId());
        assertThat(app).hasSize(2);
        assertThat(app.stream().map(AuditLog::getDetails).toList()).anyMatch(d -> d.contains("1") && d.contains("3"))
                .anyMatch(d -> d.contains("3") && d.contains("4"));
        assertThat(chainRepository.currentVersion(c.getId())).isEqualTo(avant);
    }

    private ResultActions creerApp(Environment e, RequestPostProcessor jeton, String nom, String limite) throws Exception {
        return mvc.perform(post("/api/v1/chains").with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + nom + "\",\"environmentId\":" + e.getId()
                        + (limite == null ? "" : ",\"maxProductionsSimultanees\":" + limite) + "}"));
    }

    @Test
    void creationPrendEnCompteLaLimiteEtLaRenvoie() throws Exception {
        Environment e = app("LIM-C");
        RequestPostProcessor a = admin("lim-c");
        RequestPostProcessor ed = utilisateur("lim-c-ed", "ENV:LIM-C:CHAINE:WRITE", "ENV:LIM-C:CHAINE:READ");
        // défaut : 1, vue de limite renvoyée
        creerApp(e, ed, "defaut", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.maxProductionsSimultanees").value(1))
                .andExpect(jsonPath("$.limiteProductions.effective").value(1));
        // au-dessus du plafond : 400 et rien de créé
        creerApp(e, ed, "trop", "3").andExpect(status().isBadRequest()).andExpect(content().string(containsString("plafond")));
        creerApp(e, ed, "zero", "0").andExpect(status().isBadRequest());
        ecrire("environnements/LIM-C", a, "{\"plafond\":5}").andExpect(status().isNoContent());
        creerApp(e, ed, "trois", "3").andExpect(status().isOk())
                .andExpect(jsonPath("$.maxProductionsSimultanees").value(3))
                .andExpect(jsonPath("$.limiteProductions.choisie").value(3))
                .andExpect(jsonPath("$.limiteProductions.plafond").value(5))
                .andExpect(jsonPath("$.limiteProductions.effective").value(3));
    }

    /** L'audit et la modification forment une seule transaction : audit en échec = limite inchangée. */
    @Test
    void auditEnEchecAnnuleLaModificationDeLaLimite() throws Exception {
        Environment e = app("LIM-T");
        Chain c = chain(e, "c");
        RequestPostProcessor a = admin("lim-t");
        doThrow(new IllegalStateException("audit indisponible")).when(auditSpy)
                .record(eq("UPDATE_LIMITE_PRODUCTIONS"), any(), any(), any());
        ecrire("applications/" + c.getId(), a, "{\"plafond\":4}").andExpect(status().isInternalServerError());
        ecrire("environnements/LIM-T", a, "{\"plafond\":4}").andExpect(status().isInternalServerError());
        ecrire("global", a, "{\"plafond\":4}").andExpect(status().isInternalServerError());
        assertThat(limites.derogationApplication(c.getId())).isNull();
        assertThat(limites.derogationEnvironnement(e.getId())).isNull();
        assertThat(limites.global()).isEqualTo(1);
    }
}
