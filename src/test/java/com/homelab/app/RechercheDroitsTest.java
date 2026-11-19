package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Recherche globale et listes par environnement, sécurité activée : l'utilisateur ne voit que ce qu'il peut lire. */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class RechercheDroitsTest {

    private static final AtomicInteger N = new AtomicInteger();

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired CalendarRepository calendarRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired JobTriggerRepository triggerRepository;

    DroitsDeTest droits;
    String m;
    Application a;
    Application b;
    Environment ea;
    Environment eb;
    Chain ca;
    Chain cb;

    @BeforeEach
    void preparer() {
        droits = new DroitsDeTest(contexte);
        m = "zr" + N.incrementAndGet() + Long.toString(System.nanoTime() % 100000, 36);
        a = application("RA" + m);
        b = application("RB" + m);
        droits.cataloguer(a, b);
        ea = environmentRepository.save(new Environment(("EA-" + m).toUpperCase()));
        eb = environmentRepository.save(new Environment(("EB-" + m).toUpperCase()));
        droits.cataloguer(ea, eb);
        ca = remplir(a, ea, "a");
        cb = remplir(b, eb, "b");
    }

    private Application application(String code) {
        Application x = new Application();
        x.setCode(code);
        x.setName(code);
        return applicationRepository.save(x);
    }

    /** Un exemplaire de chaque type d'objet recherchable, tous nommés « <lettre>-<m> ». */
    private Chain remplir(Application app, Environment env, String l) {
        Chain c = new Chain();
        c.setApplication(app);
        c.setEnvironment(env);
        c.setGroupe(app.getCode());
        c.setName("chaine-" + l + "-" + m);
        c = chainRepository.save(c);
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        j.setChainId(c.getId());
        j.setName("job-" + l + "-" + m);
        j.setType(JobType.SHELL);
        jobRepository.save(j);
        Connexion cx = new Connexion();
        cx.setEnvironment(env);
        cx.setName("cx-" + l + "-" + m);
        cx.setType(ConnexionType.JDBC);
        connexionRepository.save(cx);
        Calendar cal = new Calendar();
        cal.setEnvironment(env);
        cal.setName("cal-" + l + "-" + m);
        calendarRepository.save(cal);
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(c.getId());
        v.setName("VAR_" + l.toUpperCase() + "_" + m.toUpperCase());
        v.setValue("v");
        variableRepository.save(v);
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(ScheduleType.MANUAL);
        triggerRepository.save(t);
        return c;
    }

    @Test
    void voitSeulementSonApplicationEtSonEnvironnement() throws Exception {
        var jeton = droits.utilisateur("lecteur-a-" + m,
                a.getCode() + ":CHAINE:READ", a.getCode() + ":JOB:READ", a.getCode() + ":VARIABLE:READ",
                a.getCode() + ":DECLENCHEUR:READ", "ENV:" + ea.getCode() + ":CONNEXION:READ", "ENV:" + ea.getCode() + ":CALENDRIER:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.environments", hasSize(1)))
                .andExpect(jsonPath("$.environments[0].code", is(("EA-" + m).toUpperCase())))
                .andExpect(jsonPath("$.applications", hasSize(1)))
                .andExpect(jsonPath("$.applications[0].id", is(ca.getId().intValue())))
                .andExpect(jsonPath("$.jobs", hasSize(1)))
                .andExpect(jsonPath("$.jobs[0].name", is("job-a-" + m)))
                .andExpect(jsonPath("$.connexions", hasSize(1)))
                .andExpect(jsonPath("$.calendars", hasSize(1)))
                .andExpect(jsonPath("$.variables", hasSize(1)))
                .andExpect(jsonPath("$.triggers", hasSize(1)))
                .andExpect(jsonPath("$.triggers[0].targetId", is(ca.getId().intValue())));
    }

    @Test
    void droitsParEnvironnementEtParApplication() throws Exception {
        // ENV:<code> donne tout l'environnement A ; APP:<id> donne la seule application B (pas ses connexions/calendriers)
        String env = "ENV:" + ea.getCode();
        String app = "APP:" + cb.getId();
        var jeton = droits.utilisateur("envapp-" + m,
                env + ":CHAINE:READ", env + ":JOB:READ", env + ":CONNEXION:READ", env + ":CALENDRIER:READ",
                app + ":CHAINE:READ", app + ":JOB:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.applications", hasSize(2)))
                .andExpect(jsonPath("$.jobs", hasSize(2)))
                .andExpect(jsonPath("$.connexions", hasSize(1)))
                .andExpect(jsonPath("$.connexions[0].name", is("cx-a-" + m)))
                .andExpect(jsonPath("$.calendars", hasSize(1)))
                .andExpect(jsonPath("$.calendars[0].name", is("cal-a-" + m)))
                .andExpect(jsonPath("$.variables", hasSize(0)))
                .andExpect(jsonPath("$.triggers", hasSize(0)));
    }

    @Test
    void droitParTypeRespecte() throws Exception {
        // lecture de la chaîne et du job seulement : ni variables, ni déclencheurs, ni connexions, ni calendriers
        var jeton = droits.utilisateur("partiel-" + m, a.getCode() + ":CHAINE:READ", a.getCode() + ":JOB:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.applications", hasSize(1)))
                .andExpect(jsonPath("$.jobs", hasSize(1)))
                .andExpect(jsonPath("$.variables", hasSize(0)))
                .andExpect(jsonPath("$.triggers", hasSize(0)))
                .andExpect(jsonPath("$.connexions", hasSize(0)))
                .andExpect(jsonPath("$.calendars", hasSize(0)));
        // droit JOB sans droit sur la chaîne : rien
        var sansChaine = droits.utilisateur("sanschaine-" + m, a.getCode() + ":JOB:READ", a.getCode() + ":VARIABLE:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(sansChaine)).andExpect(status().isOk())
                .andExpect(jsonPath("$.applications", hasSize(0)))
                .andExpect(jsonPath("$.jobs", hasSize(0)))
                .andExpect(jsonPath("$.variables", hasSize(0)))
                .andExpect(jsonPath("$.environments", hasSize(0)));
    }

    @Test
    void sansAucunDroitRienEtSansJeton401() throws Exception {
        var rien = droits.utilisateur("rien-" + m);
        mvc.perform(get("/api/v1/search").param("q", m).with(rien)).andExpect(status().isOk())
                .andExpect(jsonPath("$.environments", hasSize(0)))
                .andExpect(jsonPath("$.applications", hasSize(0)))
                .andExpect(jsonPath("$.jobs", hasSize(0)));
        mvc.perform(get("/api/v1/search").param("q", m)).andExpect(status().isUnauthorized());
    }

    @Test
    void droitGlobalEnvironnementVoitTousLesEnvironnementsMaisPasLesApplications() throws Exception {
        var jeton = droits.utilisateur("globenv-" + m, "GLOBAL:ENVIRONNEMENT:READ", a.getCode() + ":CHAINE:READ");
        mvc.perform(get("/api/v1/search").param("q", m).with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.environments", hasSize(2)))
                .andExpect(jsonPath("$.applications", hasSize(1)))
                .andExpect(jsonPath("$.applications[0].id", is(ca.getId().intValue())));
    }

    @Test
    void listesParEnvironnementFiltreesParDroits() throws Exception {
        var jeton = droits.utilisateur("envlec-" + m, "ENV:" + ea.getCode() + ":CONNEXION:READ", "ENV:" + ea.getCode() + ":CALENDRIER:READ");
        mvc.perform(get("/api/v1/connexions").param("environmentId", ea.getId().toString()).with(jeton))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/api/v1/connexions").param("environmentId", eb.getId().toString()).with(jeton))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/v1/calendars").param("environmentId", ea.getId().toString()).with(jeton))
                .andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/api/v1/calendars").param("environmentId", eb.getId().toString()).with(jeton))
                .andExpect(jsonPath("$", hasSize(0)));
    }
}
