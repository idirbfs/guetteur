package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Recherche globale (sécurité désactivée) : forme du contrat, casse, accents, tri, limite, 400, secrets absents. */
@SpringBootTest
@AutoConfigureMockMvc
class RechercheApiTest {

    private static final AtomicInteger N = new AtomicInteger();

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired CalendarRepository calendarRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired JobTriggerRepository triggerRepository;

    private String marque() {
        return "zq" + N.incrementAndGet() + Long.toString(System.nanoTime() % 100000, 36);
    }

    private Application app(String code) {
        Application a = new Application();
        a.setCode(code);
        a.setName(code);
        return applicationRepository.save(a);
    }

    private Chain chaine(Application a, Environment e, String nom) {
        Chain c = new Chain();
        c.setApplication(a);
        c.setEnvironment(e);
        c.setGroupe(a.getCode());
        c.setName(nom);
        return chainRepository.save(c);
    }

    private Job job(Application a, Chain c, String nom, JobType type) {
        Job j = new Job();
        j.setApplication(a);
        j.setChainId(c == null ? null : c.getId());
        j.setName(nom);
        j.setType(type);
        j.setTaskPayload("echo SECRET-PAYLOAD-ZZ");
        return jobRepository.save(j);
    }

    @Test
    void contratCompletEtSecretsAbsents() throws Exception {
        String m = marque();
        Application a = app("RA" + m);
        Environment e = environmentRepository.save(new Environment("ENV-" + m));
        Chain c = chaine(a, e, "Chargement " + m);
        job(a, c, "extraction-" + m, JobType.SHELL);
        job(a, c, "porte-" + m, JobType.GATE); // les portes ne sont pas des jobs métier
        job(a, null, "orphelin-" + m, JobType.SHELL); // sans propriétaire : ignoré
        Connexion cx = new Connexion();
        cx.setApplication(a);
        cx.setEnvironment(e);
        cx.setName("base-" + m);
        cx.setType(ConnexionType.JDBC);
        cx.setSecretRef("REF-SECRETE-ZZ");
        cx.setOptions("{\"url\":\"jdbc:postgresql://hote-secret-zz/b\"}");
        connexionRepository.save(cx);
        Calendar cal = new Calendar();
        cal.setApplication(a);
        cal.setEnvironment(e);
        cal.setName("ouvres-" + m);
        calendarRepository.save(cal);
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(c.getId());
        v.setName("MOT_" + m.toUpperCase());
        v.setValue("VALEUR-SECRETE-ZZ");
        v.setSecret(true);
        variableRepository.save(v);
        Variable ancienne = new Variable();
        ancienne.setScope(VariableScope.APPLICATION);
        ancienne.setScopeId(a.getId());
        ancienne.setName("ANCIENNE_" + m.toUpperCase());
        ancienne.setValue("x");
        variableRepository.save(ancienne);
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(ScheduleType.CRON);
        t.setCronExpression("0 0 5 * * *");
        triggerRepository.save(t);

        var r = mvc.perform(get("/api/v1/search").param("q", m)).andExpect(status().isOk())
                .andExpect(jsonPath("$.q", is(m)))
                .andExpect(jsonPath("$.environments[0].code", is("ENV-" + m)))
                .andExpect(jsonPath("$.applications[0].id", is(c.getId().intValue())))
                .andExpect(jsonPath("$.applications[0].environmentId", is(e.getId().intValue())))
                .andExpect(jsonPath("$.applications[0].groupe", is("RA" + m)))
                .andExpect(jsonPath("$.jobs", hasSize(1)))
                .andExpect(jsonPath("$.jobs[0].name", is("extraction-" + m)))
                .andExpect(jsonPath("$.jobs[0].type", is("SHELL")))
                .andExpect(jsonPath("$.jobs[0].applicationId", is(c.getId().intValue())))
                .andExpect(jsonPath("$.jobs[0].environmentId", is(e.getId().intValue())))
                .andExpect(jsonPath("$.connexions[0].type", is("JDBC")))
                .andExpect(jsonPath("$.connexions[0].environmentId", is(e.getId().intValue())))
                .andExpect(jsonPath("$.calendars[0].environmentId", is(e.getId().intValue())))
                .andExpect(jsonPath("$.variables", hasSize(1)))
                .andExpect(jsonPath("$.variables[0].scope", is("CHAIN")))
                .andExpect(jsonPath("$.variables[0].applicationId", is(c.getId().intValue())))
                .andExpect(jsonPath("$.triggers").isArray())
                .andReturn();
        String brut = r.getResponse().getContentAsString();
        assertThat(brut).doesNotContain("SECRET-PAYLOAD-ZZ", "REF-SECRETE-ZZ", "hote-secret-zz", "VALEUR-SECRETE-ZZ",
                "jdbc:", "taskPayload", "secretRef", "options", "ANCIENNE_");

        // Déclencheur : retrouvé par l'expression cron et par le nom de l'application, libellé lisible
        mvc.perform(get("/api/v1/search").param("q", "chargement " + m))
                .andExpect(jsonPath("$.triggers[0].targetId", is(c.getId().intValue())))
                .andExpect(jsonPath("$.triggers[0].applicationId", is(c.getId().intValue())))
                .andExpect(jsonPath("$.triggers[0].environmentId", is(e.getId().intValue())))
                .andExpect(jsonPath("$.triggers[0].label", containsString("cron 0 0 5 * * *")))
                .andExpect(content().string(not(containsString("0 0 5 * * *\"" + "cronExpression"))));
        mvc.perform(get("/api/search").param("q", m)).andExpect(status().isOk()); // double mapping
    }

    @Test
    void insensibleALaCasseEtAuxAccents() throws Exception {
        String m = marque();
        Application a = app("RB" + m);
        Environment e = environmentRepository.save(new Environment("Écôle-" + m));
        Chain c = chaine(a, e, "Clôture Été " + m);
        job(a, c, "Générer RÉSUMÉ " + m, JobType.SHELL);
        for (String q : new String[]{"cloture ete " + m, "CLÔTURE ÉTÉ " + m, "clôture été " + m}) {
            mvc.perform(get("/api/v1/search").param("q", q)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applications[?(@.id==" + c.getId() + ")]", hasSize(1)));
        }
        mvc.perform(get("/api/v1/search").param("q", "generer resume " + m))
                .andExpect(jsonPath("$.jobs", hasSize(1)));
        mvc.perform(get("/api/v1/search").param("q", "ecole-" + m))
                .andExpect(jsonPath("$.environments[?(@.id==" + e.getId() + ")]", hasSize(1)));
        // recherche par le groupe d'une application
        mvc.perform(get("/api/v1/search").param("q", "rb" + m))
                .andExpect(jsonPath("$.applications[?(@.id==" + c.getId() + ")]", hasSize(1)));
    }

    @Test
    void caracteresJokersLittéraux() throws Exception {
        String m = marque();
        Application a = app("RC" + m);
        Environment e = environmentRepository.save(new Environment("RC-" + m));
        chaine(a, e, "a_b " + m);
        chaine(a, e, "axb " + m);
        mvc.perform(get("/api/v1/search").param("q", "a_b " + m))
                .andExpect(jsonPath("$.applications", hasSize(1)));
        mvc.perform(get("/api/v1/search").param("q", "%%" + m)).andExpect(jsonPath("$.applications", hasSize(0)));
    }

    @Test
    void triParPertinenceEtLimite() throws Exception {
        String m = marque();
        Application a = app("RD" + m);
        Environment e = environmentRepository.save(new Environment("RD-" + m));
        chaine(a, e, "zz contient " + m);
        chaine(a, e, m + " prefixe");
        chaine(a, e, m);
        chaine(a, e, m + " alpha");
        mvc.perform(get("/api/v1/search").param("q", m))
                .andExpect(jsonPath("$.applications[*].name", contains(m, m + " alpha", m + " prefixe", "zz contient " + m)));
        mvc.perform(get("/api/v1/search").param("q", m).param("limit", "2"))
                .andExpect(jsonPath("$.applications", hasSize(2)))
                .andExpect(jsonPath("$.applications[0].name", is(m)));
        mvc.perform(get("/api/v1/search").param("q", m).param("limit", "100000")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/search").param("q", m).param("limit", "0")).andExpect(status().isBadRequest());
    }

    @Test
    void rechercheTropCourteOuAbsente400() throws Exception {
        mvc.perform(get("/api/v1/search")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("au moins 2")));
        mvc.perform(get("/api/v1/search").param("q", "")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/search").param("q", " a ")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/search").param("q", "ab")).andExpect(status().isOk());
    }

    @Test
    void listesParEnvironnement() throws Exception {
        String m = marque();
        Application a = app("RE" + m);
        Environment e1 = environmentRepository.save(new Environment("RE1-" + m));
        Environment e2 = environmentRepository.save(new Environment("RE2-" + m));
        for (Environment e : new Environment[]{e1, e2}) {
            Connexion cx = new Connexion();
            cx.setApplication(a);
            cx.setEnvironment(e);
            cx.setName("cx-" + e.getCode());
            cx.setType(ConnexionType.SSH);
            cx.setSecretRef("REF-SECRETE-ZZ");
            connexionRepository.save(cx);
            Calendar cal = new Calendar();
            cal.setApplication(a);
            cal.setEnvironment(e);
            cal.setName("cal-" + e.getCode());
            calendarRepository.save(cal);
        }
        mvc.perform(get("/api/v1/connexions").param("environmentId", e1.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].name", is("cx-" + e1.getCode())));
        mvc.perform(get("/api/connexions").param("environmentId", e2.getId().toString()))
                .andExpect(jsonPath("$[0].name", is("cx-" + e2.getCode())));
        mvc.perform(get("/api/v1/connexions").param("applicationId", a.getId().toString()))
                .andExpect(jsonPath("$", hasSize(2))); // ancien paramètre inchangé
        mvc.perform(get("/api/v1/connexions")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/calendars").param("environmentId", e1.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].name", is("cal-" + e1.getCode())));
        mvc.perform(get("/api/v1/calendars").param("applicationId", a.getId().toString()))
                .andExpect(jsonPath("$", hasSize(2)));
    }

    @Test
    void paginationRetroCompatibleDesVariablesEtDeclencheurs() throws Exception {
        String m = marque();
        Application a = app("RF" + m);
        Environment e = environmentRepository.save(new Environment("RF-" + m));
        Chain c = chaine(a, e, "pg " + m);
        for (int i = 0; i < 5; i++) {
            Variable v = new Variable();
            v.setScope(VariableScope.CHAIN);
            v.setScopeId(c.getId());
            v.setName("V" + i);
            v.setValue("x" + i);
            variableRepository.save(v);
            JobTrigger t = new JobTrigger();
            t.setTargetType(TargetType.CHAIN);
            t.setTargetId(c.getId());
            t.setScheduleType(ScheduleType.MANUAL);
            triggerRepository.save(t);
        }
        mvc.perform(get("/api/v1/variables").param("scope", "CHAIN").param("scopeId", c.getId().toString()))
                .andExpect(jsonPath("$", hasSize(5)));
        mvc.perform(get("/api/v1/variables").param("scope", "CHAIN").param("scopeId", c.getId().toString())
                        .param("page", "1").param("size", "2"))
                .andExpect(jsonPath("$.items", hasSize(2))).andExpect(jsonPath("$.items[0].name", is("V2")))
                .andExpect(jsonPath("$.page", is(1))).andExpect(jsonPath("$.size", is(2))).andExpect(jsonPath("$.total", is(5)));
        mvc.perform(get("/api/v1/triggers").param("targetId", c.getId().toString()))
                .andExpect(jsonPath("$", hasSize(5)));
        mvc.perform(get("/api/v1/triggers").param("targetId", c.getId().toString()).param("page", "2").param("size", "2"))
                .andExpect(jsonPath("$.items", hasSize(1))).andExpect(jsonPath("$.total", is(5)));
        mvc.perform(get("/api/v1/triggers").param("targetId", c.getId().toString()).param("page", "9").param("size", "2"))
                .andExpect(jsonPath("$.items", hasSize(0)));
        mvc.perform(get("/api/v1/triggers").param("page", "-1")).andExpect(status().isBadRequest());
        // jobs d'une chaîne pour le menu (existant) : enveloppe paginée
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/jobs").param("page", "0").param("size", "10").param("q", "x"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total", is(0)));
    }
}
