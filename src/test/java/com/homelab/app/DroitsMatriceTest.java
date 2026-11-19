package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarKind;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.Utilisateur;
import com.homelab.app.securite.UtilisateurRepository;
import com.homelab.app.securite.VersionSecuriteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Matrice de droits (type d'objet x application) sur les routes : un utilisateur qui n'a de droits que sur A ne
 * voit ni ne modifie rien de B, et chaque écriture nomme le droit manquant.
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class DroitsMatriceTest extends AbstractVersionsTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final String JSON = "application/json";

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired CalendarRepository calendarRepository;
    @Autowired JobTriggerRepository declencheurRepository;
    @Autowired com.homelab.app.web.AppAuth appAuth;
    @Autowired AuditService audit;
    @Autowired AuditLogRepository auditRepository;
    @Autowired ProfilRepository profilRepository;
    @Autowired UtilisateurRepository utilisateurRepository;
    @Autowired VersionSecuriteRepository versionSecurite;

    DroitsDeTest droits;
    String suffixe;
    Application a;
    Application b;
    Environment envA;
    Environment envB;
    Donnees da;
    Donnees db;

    /** Un jeu d'objets d'une application. */
    record Donnees(Chain chaine, Job job, Connexion connexion, Calendar calendrier, JobTrigger declencheur,
                   Production production) {
    }

    @BeforeEach
    void preparer() {
        droits = new DroitsDeTest(contexte);
        suffixe = "M" + N.incrementAndGet() + (System.nanoTime() % 100000);
        a = application("MA" + suffixe);
        b = application("MB" + suffixe);
        envA = environnement("EA" + suffixe.toUpperCase());
        envB = environnement("EB" + suffixe.toUpperCase());
        da = donnees(a, envA, "a" + suffixe);
        db = donnees(b, envB, "b" + suffixe);
        droits.cataloguer(envA, envB);
        droits.cataloguer(da.chaine(), db.chaine());
    }

    @Autowired com.homelab.app.repository.EnvironmentRepository environnementRepository;

    private Environment environnement(String code) {
        return environnementRepository.save(new Environment(code));
    }

    private Donnees donnees(Application app, Environment env, String marque) {
        Chain chaine = new Chain();
        chaine.setApplication(app);
        chaine.setEnvironment(env);
        chaine.setName("chaine-" + marque);
        chaine = chainRepository.save(chaine);
        Job job = job(app, "job-" + marque);
        job.setChainId(chaine.getId()); // un job se juge sur sa chaîne propriétaire
        job = jobRepository.save(job);
        ChainStep etape = new ChainStep();
        etape.setChain(chaine);
        etape.setJob(job);
        etape.setName("E");
        stepRepository.save(etape);
        Connexion c = new Connexion();
        c.setApplication(app);
        c.setEnvironment(env);
        c.setName("connexion-" + marque);
        c.setType(ConnexionType.JDBC);
        c.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        c = connexionRepository.save(c);
        Calendar cal = new Calendar();
        cal.setApplication(app);
        cal.setEnvironment(env);
        cal.setName("calendrier-" + marque);
        cal.setKind(CalendarKind.STANDARD);
        cal = calendarRepository.save(cal);
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(chaine.getId());
        t.setScheduleType(ScheduleType.CRON);
        t.setCronExpression("0 0 3 * * *");
        t.setEnabled(false);
        t = declencheurRepository.save(t);
        Production p = historique(chaine, ProductionStatus.DONE_KO, etape);
        Run r = runRepository.findByProductionId(p.getId()).get(0);
        r.setStatus(RunStatus.DONE_KO);
        runRepository.save(r);
        audit.record("UPDATE_CHAIN", "chain " + chaine.getId(), "alice", "marqueur-" + marque);
        return new Donnees(chaine, job, c, cal, t, p);
    }

    /** Droit d'application (portée {@code APP:<id>}) sur la chaîne de A. */
    private String appA(String typeAction) {
        return "APP:" + da.chaine().getId() + ":" + typeAction;
    }

    private String envA(String typeAction) {
        return "ENV:" + envA.getCode() + ":" + typeAction;
    }

    private RequestPostProcessor lecteurA() {
        return droits.utilisateur("lecteurA-" + suffixe,
                appA("CHAINE:READ"), appA("JOB:READ"), envA("CONNEXION:READ"),
                envA("CALENDRIER:READ"), appA("DECLENCHEUR:READ"), appA("PRODUCTION:READ"),
                appA("PLANNING:READ"), appA("AUDIT:READ"), appA("VARIABLE:READ"),
                appA("ALERTE:READ"));
    }

    private String corps(String url, RequestPostProcessor jeton) throws Exception {
        return mvc.perform(get(url).with(jeton)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    @Test
    void listesNeMontrentQueA() throws Exception {
        RequestPostProcessor jeton = lecteurA();
        String marqueA = "a" + suffixe;
        String marqueB = "b" + suffixe;

        String chaines = corps("/api/chains", jeton);
        assertThat(chaines).contains("chaine-" + marqueA).doesNotContain("chaine-" + marqueB);
        String jobs = corps("/api/jobs", jeton);
        assertThat(jobs).contains("job-" + marqueA).doesNotContain("job-" + marqueB);
        assertThat(corps("/api/jobs?page=0&size=200&q=" + marqueB, jeton)).doesNotContain("job-" + marqueB);
        assertThat(corps("/api/connexions?applicationId=" + a.getId(), jeton)).contains("connexion-" + marqueA);
        mvc.perform(get("/api/connexions?applicationId=" + b.getId()).with(jeton)).andExpect(status().isForbidden());
        String calendriers = corps("/api/calendars", jeton);
        assertThat(calendriers).contains("calendrier-" + marqueA).doesNotContain("calendrier-" + marqueB);
        String declencheurs = corps("/api/triggers", jeton);
        assertThat(declencheurs).contains("\"targetId\":" + da.chaine().getId() + ",")
                .doesNotContain("\"targetId\":" + db.chaine().getId() + ",");
        String productions = corps("/api/productions", jeton);
        assertThat(productions).contains("chaine-" + marqueA).doesNotContain("chaine-" + marqueB);
        assertThat(corps("/api/planning", jeton)).doesNotContain(b.getCode());
        String audits = corps("/api/audit?page=0&size=200&q=marqueur-", jeton);
        assertThat(audits).contains("marqueur-" + marqueA).doesNotContain("marqueur-" + marqueB);
        // l'ancien regroupement n'est visible qu'avec GLOBAL:APPLICATION:READ
        assertThat(corps("/api/applications", jeton)).doesNotContain(a.getCode()).doesNotContain(b.getCode());
    }

    @Test
    void accesDirectABRefuse() throws Exception {
        RequestPostProcessor jeton = lecteurA();
        for (String url : List.of("/api/chains/" + db.chaine().getId(), "/api/jobs/" + db.job().getId(),
                "/api/jobs/" + db.job().getId() + "/stats", "/api/productions/" + db.production().getId() + "/runs",
                "/api/chains/" + db.chaine().getId() + "/versions", "/api/chains/" + db.chaine().getId() + "/steps",
                "/api/chains/" + db.chaine().getId() + "/dependencies", "/api/connexions/" + db.connexion().getId(),
                "/api/calendars/" + db.calendrier().getId(), "/api/calendars/" + db.calendrier().getId() + "/days",
                "/api/triggers/" + db.declencheur().getId(),
                "/api/chains/" + db.chaine().getId() + "/alert-rule", "/api/applications/" + b.getId(),
                "/api/applications/" + a.getId())) {
            mvc.perform(get(url).with(jeton)).andExpect(status().isForbidden());
        }
        // et A reste lisible
        mvc.perform(get("/api/chains/" + da.chaine().getId()).with(jeton)).andExpect(status().isOk());
        mvc.perform(get("/api/productions/" + da.production().getId() + "/runs").with(jeton)).andExpect(status().isOk());
    }

    @Test
    void lectureSeuleNePeutRienEcrire() throws Exception {
        RequestPostProcessor jeton = lecteurA();
        mvc.perform(post("/api/jobs").with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"chainId\":" + da.chaine().getId()
                                + ",\"name\":\"x\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("JOB:WRITE")));
        mvc.perform(post("/api/chains").with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"environmentId\":" + envA.getId() + ",\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + envA("CHAINE:WRITE")));
        mvc.perform(post("/api/chains/" + da.chaine().getId() + "/steps").with(jeton).contentType(JSON)
                        .content("{\"jobId\":" + da.job().getId() + ",\"name\":\"y\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/calendars/" + da.calendrier().getId() + "/days?year=2030").with(jeton).contentType(JSON)
                        .content("[]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + envA("CALENDRIER:WRITE")));
        mvc.perform(get("/api/calendars/" + da.calendrier().getId() + "/days").with(jeton)).andExpect(status().isOk());
        mvc.perform(delete("/api/connexions/" + da.connexion().getId()).with(jeton)).andExpect(status().isForbidden());
        mvc.perform(post("/api/connexions/" + da.connexion().getId() + "/test").with(jeton))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + envA("CONNEXION:WRITE")));
        mvc.perform(post("/api/triggers/" + da.declencheur().getId() + "/fire").with(jeton))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("PRODUCTION:EXECUTE")));
        mvc.perform(post("/api/productions/" + da.production().getId() + "/resume").with(jeton))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/chains/" + da.chaine().getId() + "/alert-rule").with(jeton).contentType(JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/applications").with(jeton).contentType(JSON)
                        .content("{\"code\":\"ZZ" + suffixe + "\",\"name\":\"z\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : GLOBAL:APPLICATION:WRITE"));
        mvc.perform(post("/api/agents").with(jeton).contentType(JSON).content("{\"nom\":\"ag" + suffixe + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : GLOBAL:AGENT:WRITE"));
        mvc.perform(post("/api/environments").with(jeton).contentType(JSON).content("{\"code\":\"E" + suffixe + "\"}"))
                .andExpect(status().isForbidden());
        // rien n'a été écrit
        assertThat(connexionRepository.findById(da.connexion().getId())).isPresent();
    }

    @Test
    void executeSansWrite() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("operateurA-" + suffixe, appA("PRODUCTION:EXECUTE"));
        mvc.perform(post("/api/productions/" + da.production().getId() + "/resume").with(jeton))
                .andExpect(status().isOk());
        mvc.perform(post("/api/productions/" + db.production().getId() + "/resume").with(jeton))
                .andExpect(status().isForbidden());
        // EXECUTE implique READ sur les productions
        mvc.perform(get("/api/productions/" + da.production().getId() + "/runs").with(jeton)).andExpect(status().isOk());
        mvc.perform(put("/api/jobs/" + da.job().getId()).with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"renomme\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("JOB:WRITE")));
        // pas de lecture des jobs : EXECUTE ne couvre que les productions
        mvc.perform(get("/api/jobs/" + da.job().getId()).with(jeton)).andExpect(status().isForbidden());
    }

    @Test
    void lectureGlobaleVoitToutNeModifieRien() throws Exception {
        String sujet = "lecteurGlobal-" + suffixe;
        transactions.executeWithoutResult(t -> {
            Utilisateur u = new Utilisateur();
            u.setSujet(sujet);
            u.setIdentifiant(sujet);
            u.setPremiereConnexion(Instant.now());
            u.setDerniereConnexion(Instant.now());
            u.getProfils().add(profilRepository.findByCode("LECTURE_GLOBALE").orElseThrow());
            utilisateurRepository.save(u);
            versionSecurite.verrouiller();
            versionSecurite.incrementer();
        });
        RequestPostProcessor jeton = DroitsDeTest.jeton(sujet);

        assertThat(corps("/api/chains", jeton)).contains("chaine-a" + suffixe).contains("chaine-b" + suffixe);
        assertThat(corps("/api/jobs", jeton)).contains("job-a" + suffixe).contains("job-b" + suffixe);
        assertThat(corps("/api/applications", jeton)).contains(a.getCode()).contains(b.getCode());
        assertThat(corps("/api/audit?page=0&size=200&q=marqueur-", jeton)).contains("marqueur-a" + suffixe)
                .contains("marqueur-b" + suffixe);
        mvc.perform(get("/api/chains/" + db.chaine().getId()).with(jeton)).andExpect(status().isOk());
        mvc.perform(get("/api/agents").with(jeton)).andExpect(status().isOk());
        mvc.perform(get("/api/environments").with(jeton)).andExpect(status().isOk());

        mvc.perform(post("/api/jobs").with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"x\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/chains/" + db.chaine().getId()).with(jeton)).andExpect(status().isForbidden());
        mvc.perform(post("/api/productions/" + db.production().getId() + "/resume").with(jeton))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/agents").with(jeton).contentType(JSON).content("{\"nom\":\"ag" + suffixe + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/chains/" + db.chaine().getId() + "/design").with(jeton).contentType(JSON)
                        .content("{\"version\":0,\"steps\":[],\"dependencies\":[]}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void ecritureDonneLaLecture() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("redacteurA-" + suffixe, appA("JOB:WRITE"), appA("JOB:EXECUTE_CODE"));
        mvc.perform(get("/api/jobs/" + da.job().getId()).with(jeton)).andExpect(status().isOk());
        mvc.perform(post("/api/jobs").with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"chainId\":" + da.chaine().getId()
                                + ",\"name\":\"ecrit" + suffixe + "\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isOk());
        // un job sans chaîne propriétaire n'a aucun droit (rattachement obligatoire par une tranche suivante)
        mvc.perform(post("/api/jobs").with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + a.getId() + ",\"name\":\"orphelin" + suffixe + "\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isForbidden());
        // modifier un job d'une autre application exige le droit sur sa chaîne
        mvc.perform(put("/api/jobs/" + db.job().getId()).with(jeton).contentType(JSON)
                        .content("{\"applicationId\":" + b.getId() + ",\"name\":\"deplace\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : APP:" + db.chaine().getId() + ":JOB:WRITE"));
    }

    @Test
    void publicationExigeLeDroitDeChaqueSection() throws Exception {
        RequestPostProcessor chaineSeule = droits.utilisateur("concepteur-" + suffixe, appA("CHAINE:WRITE"), appA("MEP:EXECUTE"));
        String url = "/api/chains/" + da.chaine().getId() + "/design";
        long version = chainRepository.currentVersion(da.chaine().getId());
        mvc.perform(put(url).with(chaineSeule).contentType(JSON)
                        .content("{\"version\":" + version + ",\"steps\":[],\"dependencies\":[],\"triggers\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("DECLENCHEUR:WRITE")));
        mvc.perform(put(url).with(chaineSeule).contentType(JSON)
                        .content("{\"version\":" + version + ",\"steps\":[],\"dependencies\":[],\"variables\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("VARIABLE:WRITE")));
        mvc.perform(put(url).with(chaineSeule).contentType(JSON)
                        .content("{\"version\":" + version + ",\"steps\":[],\"dependencies\":[],\"alertRule\":{\"onFailure\":false,\"onOverrun\":false}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("ALERTE:WRITE")));
        // un nouveau job exige JOB:WRITE ; le refus annule toute la publication
        String avecJob = "{\"version\":" + version + ",\"steps\":[{\"ref\":\"s\",\"name\":\"nouveau\",\"job\":{\"fields\":"
                + "{\"applicationId\":" + a.getId() + ",\"name\":\"job-neuf\",\"type\":\"SHELL\",\"taskPayload\":\"echo\"}}}],"
                + "\"dependencies\":[]}";
        mvc.perform(put(url).with(chaineSeule).contentType(JSON).content(avecJob))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Droit manquant : " + appA("JOB:WRITE")));
        assertThat(chainRepository.currentVersion(da.chaine().getId())).isEqualTo(version);
        assertThat(jobRepository.findByApplicationIdOrderByName(a.getId())).extracting(Job::getName)
                .doesNotContain("job-neuf");

        RequestPostProcessor complet = droits.utilisateur("concepteur2-" + suffixe, appA("CHAINE:WRITE"), appA("MEP:EXECUTE"),
                appA("JOB:WRITE"), appA("JOB:EXECUTE_CODE"));
        mvc.perform(put(url).with(complet).contentType(JSON).content(avecJob)).andExpect(status().isOk());
    }

    @Test
    void lAuditDesElementsDUneChaineSuitLAccesALApplication() throws Exception {
        audit.record("UPDATE_JOB", "job " + da.job().getId(), "alice", "elt-job-a" + suffixe);
        audit.record("UPDATE_JOB", "job " + db.job().getId(), "alice", "elt-job-b" + suffixe);
        audit.record("UPDATE_TRIGGER", "trigger " + da.declencheur().getId(), "alice", "elt-trigger-a" + suffixe);
        audit.record("UPDATE_CONNEXION", "connexion " + da.connexion().getId(), "alice", "elt-cx-a" + suffixe);
        audit.record("DELETE_AGENT", "agent y" + suffixe, "alice", "elt-global" + suffixe);
        String q = "/api/audit?page=0&size=200&q=elt-";

        // AUDIT:READ sur l'application A : ses jobs et déclencheurs, jamais ceux de B, ni l'environnement, ni le global
        String corpsA = corps(q, lecteurA());
        assertThat(corpsA).contains("elt-job-a" + suffixe).contains("elt-trigger-a" + suffixe)
                .doesNotContain("elt-job-b" + suffixe).doesNotContain("elt-cx-a" + suffixe)
                .doesNotContain("elt-global" + suffixe);

        // l'entrée résolue porte l'environnement et la chaîne de l'application
        var entree = auditRepository.findAll().stream()
                .filter(e -> ("elt-job-a" + suffixe).equals(e.getDetails())).findFirst().orElseThrow();
        assertThat(entree.getChainId()).isEqualTo(da.chaine().getId());
        assertThat(entree.getEnvironmentCode()).isEqualTo(envA.getCode());
        var cx = auditRepository.findAll().stream()
                .filter(e -> ("elt-cx-a" + suffixe).equals(e.getDetails())).findFirst().orElseThrow();
        assertThat(cx.getChainId()).isNull();
        assertThat(cx.getEnvironmentCode()).isEqualTo(envA.getCode());

        // l'administration (lecture globale) voit les entrées sans environnement ni chaîne
        RequestPostProcessor admin = droits.utilisateur("admin-elt-" + suffixe, "GLOBAL:ADMINISTRATION:READ");
        assertThat(corps(q, admin)).contains("elt-global" + suffixe).doesNotContain("elt-job-a" + suffixe);
    }

    @Test
    void auditSansApplicationReserveALAdministration() throws Exception {
        audit.record("DELETE_AGENT", "agent x" + suffixe, "alice", "marqueur-global" + suffixe);
        RequestPostProcessor jeton = lecteurA();
        assertThat(corps("/api/audit?page=0&size=200&q=marqueur-global" + suffixe, jeton))
                .doesNotContain("marqueur-global" + suffixe);
        RequestPostProcessor admin = droits.utilisateur("admin-audit-" + suffixe, "GLOBAL:ADMINISTRATION:READ");
        assertThat(corps("/api/audit?page=0&size=200&q=marqueur-global" + suffixe, admin))
                .contains("marqueur-global" + suffixe);
        // application résolue à l'écriture
        assertThat(auditRepository.findAll().stream()
                .filter(e -> ("marqueur-a" + suffixe).equals(e.getDetails()))
                .findFirst().orElseThrow().getChainId()).isNotNull();
    }

    @Test
    void uneAuthentificationQuiNEstPasUnJwtNOuvreRien() {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.TestingAuthenticationToken("x", "y", "ROLE_ADMIN"));
        try {
            assertThat(appAuth.possede(da.chaine(), com.homelab.app.securite.TypeDroit.JOB, com.homelab.app.securite.ActionDroit.READ)).isFalse();
            assertThat(appAuth.applicationsLisibles(com.homelab.app.securite.TypeDroit.JOB)).isEmpty();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> appAuth.assertDroitGlobal(
                            com.homelab.app.securite.TypeDroit.AGENT, com.homelab.app.securite.ActionDroit.READ))
                    .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void creerEtSupprimerUneApplicationExigeLeDroitGlobalEtInvalideLaSecurite() throws Exception {
        RequestPostProcessor gestionnaire = droits.utilisateur("gestionnaire-" + suffixe, "GLOBAL:APPLICATION:WRITE");
        String reponse = mvc.perform(post("/api/applications").with(gestionnaire).contentType(JSON)
                        .content("{\"code\":\"ZA" + suffixe + "\",\"name\":\"z\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id = json.readTree(reponse).get("id").asLong();
        mvc.perform(delete("/api/applications/" + id).with(lecteurA())).andExpect(status().isForbidden());
        mvc.perform(delete("/api/applications/" + id).with(gestionnaire)).andExpect(status().isOk());
        // WRITE implique READ : la liste complète des applications est visible
        assertThat(corps("/api/applications", gestionnaire)).contains(a.getCode()).contains(b.getCode());
    }

    @Test
    void ecrivainDeJobsVoitLesAgentsEnProjectionReduite() throws Exception {
        RequestPostProcessor jeton = droits.utilisateur("redacteur-agents-" + suffixe, appA("JOB:WRITE"));
        RequestPostProcessor gestionnaire = droits.utilisateur("gest-agents-" + suffixe, "GLOBAL:AGENT:WRITE");
        mvc.perform(post("/api/agents").with(gestionnaire).contentType(JSON).content("{\"nom\":\"ag" + suffixe + "\"}"))
                .andExpect(status().isCreated());
        assertThat(corps("/api/agents", gestionnaire)).contains("\"hote\"");
        String corps = corps("/api/agents", jeton);
        assertThat(corps).contains("ag" + suffixe).doesNotContain("\"hote\"").doesNotContain("\"os\"").doesNotContain("\"java\"")
                .doesNotContain("runsMax");
        RequestPostProcessor sans = droits.utilisateur("sans-agents-" + suffixe, appA("CHAINE:READ"));
        mvc.perform(get("/api/agents").with(sans)).andExpect(status().isForbidden());
    }

    @Test
    void sansProfilToutEstRefuse() throws Exception {
        RequestPostProcessor sansDroit = DroitsDeTest.jeton("sans-profil-" + suffixe);
        mvc.perform(get("/api/chains/" + da.chaine().getId()).with(sansDroit)).andExpect(status().isForbidden());
        mvc.perform(get("/api/chains").with(sansDroit)).andExpect(status().isOk()).andExpect(content().json("[]"));
    }
}
