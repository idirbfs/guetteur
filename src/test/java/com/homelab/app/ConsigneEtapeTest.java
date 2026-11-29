package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Consigne d'exploitation et geste conseillé d'une étape (#274) : conception, instantané, restauration, incident. */
class ConsigneEtapeTest extends PlacementTestBase {

    private static Map<String, Object> avecConsigne(Map<String, Object> etape, String consigne, String action) {
        Map<String, Object> e = new LinkedHashMap<>(etape);
        if (consigne != null) {
            e.put("consigne", consigne);
        }
        if (action != null) {
            e.put("actionConseillee", action);
        }
        return e;
    }

    @Test
    void publieeVersionneeRestaureeEtAfficheeSurLIncident() throws Exception {
        Environment app = application("CONSIGNE");
        Chain chain = chaine(app, "FACTURATION");
        Job job = jobDe(chain, "EXPORT_COMPTA");
        ChainStep step = etape(chain, job, "EXPORT", null, null);

        publier(chain, version(chain), List.of(avecConsigne(etapeExistante(step, null, null), "x", "PRENDRE")), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("actionConseillee"));
        publier(chain, version(chain), List.of(avecConsigne(etapeExistante(step, null, null), "x".repeat(2001), null)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("consigne"));

        publier(chain, version(chain), List.of(avecConsigne(etapeExistante(step, null, null),
                "Vérifier le serveur SFTP puis relancer", "RELANCER")), List.of()).andExpect(status().isOk());
        ChainStep publiee = relue(step);
        assertThat(publiee.getConsigne()).isEqualTo("Vérifier le serveur SFTP puis relancer");
        assertThat(publiee.getActionConseillee()).isEqualTo("RELANCER");
        long avecLaConsigne = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0).getNumero();
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0).getSnapshot())
                .contains("Vérifier le serveur SFTP");
        assertThat(audits(chain)).anyMatch(l -> l.getDetails() != null && l.getDetails().contains("consigne"));

        // champs absents : inchangés ; vides : effacés
        publier(chain, version(chain), List.of(etapeExistante(step, null, null)), List.of()).andExpect(status().isOk());
        assertThat(relue(step).getConsigne()).isEqualTo("Vérifier le serveur SFTP puis relancer");
        publier(chain, version(chain), List.of(avecConsigne(etapeExistante(step, null, null), "", "")), List.of())
                .andExpect(status().isOk());
        assertThat(relue(step).getConsigne()).isNull();
        assertThat(relue(step).getActionConseillee()).isNull();

        // restauration de la version qui portait la consigne
        mvc.perform(post("/api/v1/chains/" + chain.getId() + "/versions/" + avecLaConsigne + "/restore")
                        .header("X-Operator", "alice").contentType("application/json")
                        .content("{\"version\":" + version(chain) + "}"))
                .andExpect(status().isOk());
        assertThat(relue(step).getConsigne()).isEqualTo("Vérifier le serveur SFTP puis relancer");
        String yaml = mvc.perform(get("/api/v1/chains/" + chain.getId() + "/export"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(yaml).contains("consigne: Vérifier le serveur SFTP puis relancer").contains("actionConseillee: RELANCER");

        // l'incident de l'étape porte la consigne et le geste conseillé
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.now());
        p.setStatus(ProductionStatus.DONE_KO);
        p = productionRepository.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(relue(step));
        r.setJob(job);
        r.setStatus(RunStatus.DONE_KO);
        r.setAttempt(1);
        r.setEndedAt(Instant.now());
        runRepository.save(r);
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", chain.getId().toString()))
                .andExpect(jsonPath("$.incidents[0].consigne").value("Vérifier le serveur SFTP puis relancer"))
                .andExpect(jsonPath("$.incidents[0].actionConseillee").value("RELANCER"));
    }
}
