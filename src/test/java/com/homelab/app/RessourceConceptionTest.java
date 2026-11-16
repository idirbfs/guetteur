package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceType;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.RessourceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Priorité et ressources d'un job publiés par l'éditeur : validation, écriture, audit, instantané de version. */
class RessourceConceptionTest extends PlacementTestBase {

    @Autowired RessourceRepository ressourceRepository;
    @Autowired JobRessourceRepository jobRessourceRepository;
    @Autowired EnvironmentRepository environmentRepository;

    private Ressource ressource(Environment env, String nom, RessourceType type, int capacite) {
        Ressource r = new Ressource();
        r.setEnvironment(env);
        r.setName(nom);
        r.setType(type);
        r.setCapacite(capacite);
        return ressourceRepository.save(r);
    }

    /** Étape existante dont le job est renvoyé avec ses champs et la priorité / les ressources voulues. */
    private Map<String, Object> etapeAvecJob(com.homelab.app.domain.ChainStep step, Application app, Integer priorite,
                                             List<Map<String, Object>> ressources) {
        Job j = step.getJob();
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", j.getName());
        champs.put("type", "SHELL");
        champs.put("taskPayload", j.getTaskPayload());
        if (priorite != null) {
            champs.put("priorite", priorite);
        }
        if (ressources != null) {
            champs.put("ressources", ressources);
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", "s" + step.getId());
        e.put("id", step.getId());
        e.put("name", step.getName());
        e.put("job", Map.of("id", j.getId(), "fields", champs));
        return e;
    }

    @Test
    void laPubicationEcritPrioriteEtRessourcesPuisLesTraceDansAuditEtInstantane() throws Exception {
        Application app = application("RC-OK");
        Chain chain = chaine(app, "c-ok");
        var a = etape(chain, job(app, "extraire"), "A", null, null);
        Ressource m = ressource(chain.getEnvironment(), "verrou-base", RessourceType.MUTEX, 1);
        Ressource q = ressource(chain.getEnvironment(), "licences", RessourceType.QUOTA, 5);

        publier(chain, 0, List.of(etapeAvecJob(a, app, 7, List.of(
                Map.of("ressourceId", q.getId(), "quantite", 3), Map.of("ressourceId", m.getId(), "quantite", 1)))), List.of())
                .andExpect(status().isOk());

        assertThat(jobRepository.findById(a.getJob().getId()).orElseThrow().getPriorite()).isEqualTo(7);
        assertThat(jobRessourceRepository.findByJobIdOrderByRessourceId(a.getJob().getId())).hasSize(2);
        assertThat(auditUnique(chain, "PUBLISH_CHAIN_DESIGN").getDetails())
                .contains("priorite 0 → 7").contains("licences×3").contains("verrou-base×1");
        ChainVersion v = versionRepository.findAll().stream().filter(x -> x.getChainId().equals(chain.getId())).findFirst().orElseThrow();
        JsonNode jobSnap = lire(v.getSnapshot()).get("jobs").get(0);
        assertThat(jobSnap.get("priorite").asInt()).isEqualTo(7);
        assertThat(jobSnap.get("ressources").get(0).get("ressource").asText()).isEqualTo("licences");
        assertThat(jobSnap.get("ressources").get(1).get("ressource").asText()).isEqualTo("verrou-base");
        assertThat(jobSnap.get("ressources").get(0).get("quantite").asInt()).isEqualTo(3);
    }

    @Test
    void uneRessourceAbsenteLaisseLesRessourcesInchangeesEtUneListeVideLesRetire() throws Exception {
        Application app = application("RC-ABS");
        Chain chain = chaine(app, "c-abs");
        var a = etape(chain, job(app, "extraire"), "A", null, null);
        Ressource m = ressource(chain.getEnvironment(), "r1", RessourceType.MUTEX, 1);
        publier(chain, 0, List.of(etapeAvecJob(a, app, null, List.of(Map.of("ressourceId", m.getId())))), List.of())
                .andExpect(status().isOk());

        publier(chain, 1, List.of(etapeAvecJob(a, app, 3, null)), List.of()).andExpect(status().isOk());
        assertThat(jobRessourceRepository.findByJobIdOrderByRessourceId(a.getJob().getId())).hasSize(1);

        publier(chain, 2, List.of(etapeAvecJob(a, app, null, List.of())), List.of()).andExpect(status().isOk());
        assertThat(jobRessourceRepository.findByJobIdOrderByRessourceId(a.getJob().getId())).isEmpty();
    }

    @Test
    void uneRessourceDUnAutreEnvironnementUneQuantiteTropGrandeEtUnDoublonSontRefuses() throws Exception {
        Application app = application("RC-KO");
        Chain chain = chaine(app, "c-ko");
        var a = etape(chain, job(app, "extraire"), "A", null, null);
        Environment autre = environmentRepository.save(new Environment("AUTRE-" + System.nanoTime() % 100000));
        Ressource etrangere = ressource(autre, "etrangere", RessourceType.MUTEX, 1);
        Ressource petite = ressource(chain.getEnvironment(), "petite", RessourceType.QUOTA, 2);

        publier(chain, 0, List.of(etapeAvecJob(a, app, null, List.of(Map.of("ressourceId", etrangere.getId())))), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.ressources"))
                .andExpect(jsonPath("$.problems[0].message").value(containsString("autre environnement")));
        publier(chain, 0, List.of(etapeAvecJob(a, app, null, List.of(Map.of("ressourceId", petite.getId(), "quantite", 3)))), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(containsString("dépasse la capacité")));
        publier(chain, 0, List.of(etapeAvecJob(a, app, null, List.of(Map.of("ressourceId", petite.getId()),
                Map.of("ressourceId", petite.getId())))), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(containsString("deux fois")));
        publier(chain, 0, List.of(etapeAvecJob(a, app, 5000, null)), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.priorite"));

        assertThat(version(chain)).as("aucune écriture").isZero();
        assertThat(jobRessourceRepository.findByJobIdOrderByRessourceId(a.getJob().getId())).isEmpty();
    }
}
