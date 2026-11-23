package com.homelab.app.execution.lecture;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Jeu de données commun des tests de parité (mode redis, magasin en mémoire). Il est d'abord posé dans postgres (c'est la
 * référence : ce que le mode postgres sert), puis déplacé dans le magasin avec les MÊMES identifiants : les écrans doivent
 * rendre exactement la même réponse, que les lignes soient dans l'archive, dans le magasin, ou dans les deux (le magasin
 * l'emporte, sans doublon).
 */
@Component
public class JeuDeParite {

    public static final LocalDate D = LocalDate.of(2026, 11, 23);
    public static final Instant T = Instant.parse("2026-11-23T10:00:00Z");

    @Autowired EnvironmentRepository environnements;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired AgentRepository agents;
    @Autowired(required = false) MagasinExecutions magasin; // absent en mode postgres
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;

    /** Données créées : environnement, deux chaînes, agent et productions. */
    public static final class Jeu {
        public Environment env;
        public Chain a;
        public Chain b;
        public Agent agent;
        public List<Production> productions = new ArrayList<>();
        public Map<String, Run> runs = new LinkedHashMap<>();
        public Map<String, Job> jobs = new LinkedHashMap<>();
        public Map<String, ChainStep> etapes = new LinkedHashMap<>();

        public Production production(String nom) {
            return productions.stream().filter(p -> nom.equals(p.getChain().getName() + "|" + p.getDateProduction() + "|" + p.getOccurrence()))
                    .findFirst().orElseThrow();
        }
    }

    private Job job(Jeu j, Chain c, String cle, JobType type) {
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName(cle + "-" + c.getName());
        job.setType(type);
        job.setTaskPayload("true");
        job = jobs.save(job);
        j.jobs.put(cle + (c == j.a ? "a" : "b"), job);
        return job;
    }

    private ChainStep etape(Jeu j, Chain c, Job job, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName(nom);
        s = etapes.save(s);
        j.etapes.put(nom, s);
        return s;
    }

    private Production prod(Jeu j, Chain c, LocalDate date, int occurrence, ProductionStatus statut, Instant debut, Instant fin) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(date);
        p.setOccurrence(occurrence);
        p.setStatus(statut);
        p.setStartedAt(debut);
        p.setEndedAt(fin);
        p = productions.save(p);
        j.productions.add(p);
        return p;
    }

    private record Extras(boolean force, Long retard, String instance, String motif) {
    }

    private final Map<Long, Extras> extras = new LinkedHashMap<>();

    private Run run(Jeu j, String cle, Production p, ChainStep e, Job job, RunStatus statut, int tentative, Instant debut, Instant fin,
                    Integer code, String details, boolean saute, Extras x) {
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(e);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(tentative);
        r.setStartedAt(debut);
        r.setEndedAt(fin);
        r.setExitCode(code);
        r.setDetails(details);
        r.setSkippedByOperator(saute);
        if (fin != null && debut != null) {
            r.setFinEnregistreeLe(fin.plusSeconds(1));
        }
        if (x != null && x.instance() != null && x.instance().startsWith("agent:")) {
            r.setAgent(j.agent);
        }
        r = runs.save(r);
        j.runs.put(cle, r);
        extras.put(r.getId(), x == null ? new Extras(false, null, null, null) : x);
        return r;
    }

    private static Instant t(long minutes) {
        return T.plus(Duration.ofMinutes(minutes));
    }

    /** Pose le jeu dans postgres (dans la transaction du test). */
    public Jeu creerEnPostgres() {
        Jeu j = new Jeu();
        String code = "PAR" + System.nanoTime();
        Environment env = new Environment();
        env.setCode(code);
        j.env = environnements.save(env);
        Chain a = new Chain();
        a.setEnvironment(j.env);
        a.setName("par-a-" + code);
        j.a = chaines.save(a);
        Chain b = new Chain();
        b.setEnvironment(j.env);
        b.setName("par-b-" + code);
        j.b = chaines.save(b);
        Agent ag = new Agent();
        ag.setNom("agent-" + code);
        ag.setJetonEmpreinte(code + "-empreinte");
        j.agent = agents.save(ag);

        Job aShell = job(j, a, "shell", JobType.SHELL);
        Job aHttp = job(j, a, "http", JobType.HTTP);
        Job aK8s = job(j, a, "k8s", JobType.K8S_JOB);
        Job aAgent = job(j, a, "agent", JobType.AGENT);
        Job bShell = job(j, b, "shell", JobType.SHELL);
        Job bHttp = job(j, b, "http", JobType.HTTP);
        ChainStep a1 = etape(j, a, aShell, "A1");
        ChainStep a2 = etape(j, a, aHttp, "A2");
        ChainStep a3 = etape(j, a, aK8s, "A3");
        ChainStep a4 = etape(j, a, aAgent, "A4");
        ChainStep b1 = etape(j, b, bShell, "B1");
        ChainStep b2 = etape(j, b, bHttp, "B2");

        Production p1 = prod(j, a, D.minusDays(2), 0, ProductionStatus.DONE_KO, t(-2880), t(-2820));
        p1.setEnErreur(true);
        p1.setMessageErreur("erreur applicative");
        productions.save(p1);
        run(j, "r11", p1, a1, aShell, RunStatus.DONE_KO, 2, t(-2880), t(-2879), 2, "échec : boom", false, new Extras(false, 120L, "pod-a", null));
        run(j, "r12", p1, a2, aHttp, RunStatus.SKIPPED, 0, null, null, null, null, false, null);
        Production p2 = prod(j, a, D.minusDays(1), 0, ProductionStatus.DONE_OK, t(-1440), t(-1420));
        run(j, "r21", p2, a1, aShell, RunStatus.DONE_OK, 1, t(-1440), t(-1439), 0, "ok", false, new Extras(false, 5L, "pod-a", null));
        run(j, "r22", p2, a2, aHttp, RunStatus.DONE_KO, 3, t(-1438), t(-1437), 7, "Réconcilié après un crash", false,
                new Extras(false, null, "pod-b", null));
        Production p3 = prod(j, a, D, 0, ProductionStatus.RUNNING, t(-30), null);
        run(j, "r31", p3, a1, aShell, RunStatus.DONE_OK, 1, t(-30), t(-29), 0, null, false, new Extras(true, 10L, "pod-a", null));
        run(j, "r32", p3, a2, aHttp, RunStatus.RUNNING, 1, t(-5), null, null, null, false, new Extras(false, 300L, "pod-b", null));
        run(j, "r33", p3, a3, aK8s, RunStatus.PENDING, 0, null, null, null, null, false,
                new Extras(false, null, null, "en attente d'un thread d'exécution K8S_JOB"));
        run(j, "r34", p3, a4, aAgent, RunStatus.RUNNING, 1, t(-8), null, null, null, false, new Extras(false, 40L, "agent:1", null));
        Production p4 = prod(j, b, D.minusDays(1), 0, ProductionStatus.ABORTED, t(-1200), t(-1140));
        run(j, "r41", p4, b1, bShell, RunStatus.ABORTED, 1, t(-1200), t(-1140), null, "arrêté", false, null);
        run(j, "r42", p4, b2, bHttp, RunStatus.WAITING, 0, null, null, null, null, false, null);
        Production p5 = prod(j, b, D, 0, ProductionStatus.DONE_OK, t(-180), t(-120));
        run(j, "r51", p5, b1, bShell, RunStatus.DONE_OK, 1, t(-180), t(-178), 0, "ok", false, new Extras(false, 50L, "pod-a", null));
        run(j, "r52", p5, b2, bHttp, RunStatus.DONE_OK, 1, t(-120), t(-118), 0, "sortie ok", false, new Extras(false, 0L, "pod-b", null));
        Production p6 = prod(j, b, D, 1, ProductionStatus.PENDING, null, null);
        run(j, "r61", p6, b1, bShell, RunStatus.PENDING, 0, null, null, null, null, false, null);
        run(j, "r62", p6, b2, bHttp, RunStatus.WAITING, 0, null, null, null, null, false, null);
        Production p7 = prod(j, b, D.minusDays(3), 0, ProductionStatus.SKIPPED, null, null);
        run(j, "r71", p7, b1, bShell, RunStatus.SKIPPED, 0, null, null, null, "sauté par l'opérateur", true, null);

        em.flush();
        for (Map.Entry<Long, Extras> e : extras.entrySet()) {
            Extras x = e.getValue();
            String instance = x.instance() != null && x.instance().startsWith("agent:") ? null : x.instance();
            jdbc.update("update run set forced = ?, retard_ms = ?, instance_id = ?, motif_attente = ? where id = ?",
                    x.force(), x.retard(), instance, x.motif(), e.getKey());
        }
        em.clear();
        return j;
    }

    /** Copie le jeu (relu dans postgres) dans le magasin, avec les mêmes identifiants. */
    public void verserDansLeMagasin(Jeu j) {
        MagasinMemoire m = (MagasinMemoire) magasin;
        for (Production p : productions.findAll()) {
            if (!j.productions.stream().anyMatch(x -> x.getId().equals(p.getId()))) {
                continue;
            }
            List<EtatRun> liste = new ArrayList<>();
            for (Run r : runs.findByProductionId(p.getId())) {
                liste.add(new EtatRun(r.getId(), p.getId(), r.getChainStep().getId(), r.getJob().getId(), r.getJob().getType(),
                        r.getStatus(), r.getAttempt(), r.getStartedAt(), r.getEndedAt(), r.getInstanceId(), r.getExitCode(),
                        r.getMotifAttente(), r.isSkippedByOperator(), r.getDetails()));
            }
            m.creerProduction(new EtatProduction(p.getId(), p.getChain().getId(), p.getDateProduction(), p.getOccurrence(),
                    p.getStatus(), p.getChain().getVersion().intValue(), p.getScheduledAt()), liste);
            Map<String, String> champs = new LinkedHashMap<>();
            if (p.getStartedAt() != null) champs.put("debut", p.getStartedAt().toString());
            if (p.getEndedAt() != null) champs.put("fin", p.getEndedAt().toString());
            champs.put("enErreur", p.isEnErreur() ? "1" : "0");
            if (p.getMessageErreur() != null) champs.put("messageErreur", p.getMessageErreur());
            m.poserProduction(p.getId(), null, champs);
            for (Run r : runs.findByProductionId(p.getId())) {
                Map<String, String> c = new LinkedHashMap<>();
                c.put("force", r.isForced() ? "1" : "0");
                if (r.getRetardMs() != null) c.put("retardMs", String.valueOf(r.getRetardMs()));
                if (r.getAgentId() != null) c.put("agent", String.valueOf(r.getAgentId()));
                if (r.getFinEnregistreeLe() != null) c.put("finEnregistree", r.getFinEnregistreeLe().toString());
                m.poserRun(p.getId(), r.getId(), c);
            }
        }
    }

    /** Retire du postgres les runs et productions du jeu : elles ne vivent plus que dans le magasin. */
    public void viderPostgres(Jeu j) {
        viderPostgres(j.productions);
    }

    /** Retire du postgres ces productions et leurs runs. */
    public void viderPostgres(List<Production> aRetirer) {
        for (Production p : aRetirer) {
            jdbc.update("delete from run where production_id = ?", p.getId());
        }
        for (Production p : aRetirer) {
            jdbc.update("delete from production where id = ?", p.getId());
        }
        em.clear();
    }

    public void viderLeMagasin() {
        ((MagasinMemoire) magasin).vider();
    }
}
