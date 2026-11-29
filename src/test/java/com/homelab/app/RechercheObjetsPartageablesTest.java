package com.homelab.app;

import com.homelab.app.agent.AgentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #283 : suggestions à la frappe. Catégories {@code ressources} et {@code agents}, total par catégorie, classement
 * (préfixe avant « contient », insensible à la casse et aux accents), rattachement des objets globaux (« utilisé par ») et
 * droits : ne renvoie que ce que l'appelant peut lire.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class RechercheObjetsPartageablesTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationContext contexte;
    @Autowired AgentService agents;

    private final List<String> aRetirer = new ArrayList<>();

    @AfterEach
    void retirer() {
        for (String m : aRetirer) {
            jdbc.update("delete from job_ressource where ressource_id in (select id from ressource where name like ?)", "%" + m + "%");
            jdbc.update("delete from ressource where name like ?", "%" + m + "%");
            jdbc.update("delete from connexion where name like ?", "%" + m + "%");
        }
        aRetirer.clear();
    }

    private long insere(String sql, Object... args) {
        var cle = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c -> {
            var ps = c.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, cle);
        return cle.getKey().longValue();
    }

    private long ressource(Long env, String nom) {
        return insere("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at) "
                + "values (?, ?, 'MUTEX', 1, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", env, nom);
    }

    @Test
    void ressourcesAgentsTotauxClassementEtRattachement() throws Exception {
        String m = "zq" + System.nanoTime() % 1_000_000_000L;
        aRetirer.add(m);
        String code = "SR" + System.nanoTime() % 1_000_000_000L;
        long env = insere("insert into environment (code) values (?)", code);
        long chaine = insere("insert into chain (environment_id, name) values (?, 'appli')", env);
        long job = insere("insert into job (name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, enabled, "
                + "propager_erreur, chain_id, priorite) values ('j', 'SHELL', 'true', 60, 0, 10, true, true, ?, 0)", chaine);
        jdbc.update("insert into chain_step (chain_id, job_id, name, order_hint, retired) values (?, ?, 'j', 1, false)", chaine, job);
        long prefixe = ressource(null, m + "-verrou");
        long contient = ressource(null, "le-" + m.toUpperCase() + "-bis");
        jdbc.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 1)", job, prefixe);
        long agent = agents.creer(m + "-agent", null, null, "test").agent().getId();
        jdbc.update("update job set agent_id = ? where id = ?", agent, job);

        var admin = new DroitsDeTest(contexte).utilisateur("admin-" + m, "GLOBAL:RESSOURCE:READ", "GLOBAL:AGENT:READ",
                "GLOBAL:ENVIRONNEMENT:READ", "ENV:" + code + ":CHAINE:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(admin)).andExpect(status().isOk())
                // le nom qui commence par q d'abord, puis celui qui le contient (casse ignorée)
                .andExpect(jsonPath("$.ressources[0].name").value(m + "-verrou"))
                .andExpect(jsonPath("$.ressources[1].name").value("le-" + m.toUpperCase() + "-bis"))
                .andExpect(jsonPath("$.ressources[0].type").value("MUTEX"))
                .andExpect(jsonPath("$.ressources[0].environmentId").doesNotExist())
                // objet global : les environnements qui l'utilisent
                .andExpect(jsonPath("$.ressources[0].environnements[0]").value(code))
                .andExpect(jsonPath("$.ressources[1].environnements.length()").value(0))
                .andExpect(jsonPath("$.agents[0].name").value(m + "-agent"))
                .andExpect(jsonPath("$.agents[0].environnements[0]").value(code))
                .andExpect(jsonPath("$.totaux.ressources").value(2))
                .andExpect(jsonPath("$.totaux.agents").value(1))
                .andExpect(jsonPath("$.totaux.connexions").value(0));
        // limit s'applique par catégorie, le total reste exact (« +1 autre »)
        mvc.perform(get("/api/v1/search").param("q", m).param("limit", "1").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ressources.length()").value(1))
                .andExpect(jsonPath("$.totaux.ressources").value(2));
        // une seule lettre : pas de minimum
        mvc.perform(get("/api/v1/search").param("q", "z").with(admin)).andExpect(status().isOk());
        // accents et casse : « é » trouve « e »
        long accent = ressource(null, m + "-Équipe");
        mvc.perform(get("/api/v1/search").param("q", m + "-equipe").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ressources[0].id").value(accent));
    }

    @Test
    void neRendQueCeQueLAppelantPeutLire() throws Exception {
        String m = "zv" + System.nanoTime() % 1_000_000_000L;
        aRetirer.add(m);
        String a = "VA" + System.nanoTime() % 1_000_000_000L;
        String b = "VB" + System.nanoTime() % 1_000_000_000L;
        long envA = insere("insert into environment (code) values (?)", a);
        long envB = insere("insert into environment (code) values (?)", b);
        long privee = ressource(envB, m + "-privee");          // propriétaire B : invisible pour qui ne voit que A
        long partagee = ressource(envB, m + "-partagee");     // propriétaire B, partagée avec A
        jdbc.update("insert into ressource_partage (ressource_id, environment_id) values (?, ?)", partagee, envA);
        long globale = ressource(null, m + "-globale");
        jdbc.update("insert into connexion (environment_id, name, type, created_at, updated_at) values (NULL, ?, 'SSH', "
                + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", m + "-cx");

        var voitA = new DroitsDeTest(contexte).utilisateur("voit-a-" + m, "ENV:" + a + ":CHAINE:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(voitA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ressources[?(@.id==" + globale + ")]").isNotEmpty())
                .andExpect(jsonPath("$.ressources[?(@.id==" + partagee + ")]").isNotEmpty())
                .andExpect(jsonPath("$.ressources[?(@.id==" + privee + ")]").isEmpty())
                .andExpect(jsonPath("$.totaux.ressources").value(2))
                .andExpect(jsonPath("$.connexions.length()").value(1))
                .andExpect(jsonPath("$.agents.length()").value(0)); // pas GLOBAL:AGENT:READ

        var aveugle = new DroitsDeTest(contexte).utilisateur("aveugle-" + m);
        mvc.perform(get("/api/v1/search").param("q", m).with(aveugle)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ressources.length()").value(0))
                .andExpect(jsonPath("$.connexions.length()").value(0))
                .andExpect(jsonPath("$.totaux.ressources").value(0));
    }
}
