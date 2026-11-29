package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.agent.AgentService;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.UnknownVariableException;
import com.homelab.app.scheduler.run.executors.K8sJobExecutor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Vérifie, avant une mise en production, tout ce qui est externe à l'ordonnanceur dans la conception proposée : adresses HTTP
 * (DNS et connexion TCP, aucune requête métier n'est envoyée), connexions SSH, SQL, SFTP, FILE_WATCH, courriel et Kafka (le test
 * de la connexion), accès à l'API Kubernetes (Jobs K8S_JOB) et état des agents (jobs AGENT). Les contrôles tournent en
 * parallèle, chacun borné dans le temps ; rien n'est écrit, et aucune valeur de secret n'apparaît dans un message. Les étapes
 * sans dépendance externe (SHELL, sous-chaînes, portes) ne produisent pas de contrôle.
 */
@Service
public class VerificationExterne {

    /** Un contrôle : l'étape, la dépendance visée et son résultat (message sans secret). */
    public record Controle(String ref, String etape, String type, String cible, boolean ok, String message, long dureeMs) {
    }

    /** Étape à vérifier : le job tel qu'il sera après la mise en production. */
    private record Etape(String ref, String nom, JobType type, String payload, Long environnementId, Long agentId) {
    }


    private final JobRepository jobs;
    private final ConnexionRepository connexions;
    private final ConnexionTester testeur;
    private final AgentRepository agents;
    private final AgentService agentService;
    private final VariableService variables;
    private final ObjectProvider<K8sJobExecutor> kubernetes;
    private final ObjectMapper json;
    /** Session en lecture seule autour des contrôles qui lisent des entités (relations paresseuses) dans les threads du pool. */
    private final TransactionTemplate session;
    private final TemplateRenderer rendu = new TemplateRenderer();
    /** Pool des contrôles ({@code scheduler.publication.verification-threads}). */
    private final ExecutorService pool;
    /** Durée maximale d'un contrôle, en s ({@code scheduler.publication.verification-delai-secondes}). */
    private final long delaiControleS;
    /** Délai d'ouverture TCP, en ms ({@code scheduler.publication.verification-delai-tcp-ms}). */
    private final int delaiTcpMs;

    public VerificationExterne(JobRepository jobs, ConnexionRepository connexions, ConnexionTester testeur,
                               AgentRepository agents, AgentService agentService, VariableService variables,
                               ObjectProvider<K8sJobExecutor> kubernetes, ObjectMapper json,
                               PlatformTransactionManager transactions, SchedulerProperties properties) {
        SchedulerProperties.Publication reglages = properties.getPublication();
        this.pool = Executors.newFixedThreadPool(reglages.getVerificationThreads(), r -> {
            Thread t = new Thread(r, "verification-externe");
            t.setDaemon(true);
            return t;
        });
        this.delaiControleS = reglages.getVerificationDelaiSecondes();
        this.delaiTcpMs = reglages.getVerificationDelaiTcpMs();
        this.session = new TransactionTemplate(transactions);
        this.session.setReadOnly(true);
        this.jobs = jobs;
        this.connexions = connexions;
        this.testeur = testeur;
        this.agents = agents;
        this.agentService = agentService;
        this.variables = variables;
        this.kubernetes = kubernetes;
        this.json = json;
    }

    /** Tous les contrôles de la conception (instantané de l'éditeur) de la chaîne ; vide s'il n'y a rien d'externe. */
    public List<Controle> verifier(Chain chaine, JsonNode etat) {
        Map<String, String> vars = variables.resolvePourVerification(chaine);
        List<Etape> etapes = etapes(chaine, etat);
        Map<Future<Controle>, Etape> attente = new java.util.LinkedHashMap<>();
        List<Controle> out = new ArrayList<>();
        for (Etape e : etapes) {
            Callable<Controle> tache = tache(e, vars);
            if (tache != null) {
                attente.put(pool.submit(tache), e);
            }
        }
        for (Map.Entry<Future<Controle>, Etape> en : attente.entrySet()) {
            Etape e = en.getValue();
            try {
                out.add(en.getKey().get(delaiControleS, TimeUnit.SECONDS));
            } catch (TimeoutException ex) {
                en.getKey().cancel(true);
                out.add(new Controle(e.ref(), e.nom(), e.type().name(), "", false, "Délai dépassé (" + delaiControleS + " s)", delaiControleS * 1000));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                out.add(new Controle(e.ref(), e.nom(), e.type().name(), "", false, "Vérification interrompue", 0));
            } catch (ExecutionException ex) {
                out.add(new Controle(e.ref(), e.nom(), e.type().name(), "", false,
                        "Vérification impossible : " + message(ex.getCause()), 0));
            }
        }
        return out;
    }

    /** Vrai si aucun contrôle n'est rouge (une conception sans dépendance externe est verte). */
    public static boolean toutVert(List<Controle> controles) {
        return controles.stream().allMatch(Controle::ok);
    }

    // ---- lecture de la conception ----

    private List<Etape> etapes(Chain chaine, JsonNode etat) {
        List<Etape> out = new ArrayList<>();
        JsonNode steps = etat == null ? null : etat.get("steps");
        if (steps == null || !steps.isArray()) {
            return out;
        }
        for (JsonNode s : steps) {
            JsonNode job = s.get("job");
            if (job == null || job.isNull()) {
                continue;
            }
            Job base = job.hasNonNull("id") ? jobs.findById(job.get("id").asLong()).orElse(null) : null;
            JsonNode f = job.get("fields");
            String type = f != null && f.hasNonNull("type") ? f.get("type").asText() : base != null ? base.getType().name() : null;
            if (type == null) {
                continue;
            }
            JobType jt;
            try {
                jt = JobType.valueOf(type);
            } catch (IllegalArgumentException e) {
                continue;
            }
            // payload masqué par les droits (absent du brouillon) : celui du job existant
            String payload = f != null && f.hasNonNull("taskPayload") ? f.get("taskPayload").asText()
                    : base != null ? base.getTaskPayload() : null;
            Long environnement = chaine.getEnvironment().getId(); // les connexions se résolvent dans l'environnement de la chaîne
            Long agent = null;
            if (f != null && f.hasNonNull("agentId")) {
                agent = f.get("agentId").asLong();
            } else if (base != null && base.getAgent() != null) {
                agent = base.getAgent().getId();
            }
            out.add(new Etape(s.path("ref").asText(""), s.path("name").asText(""), jt, payload, environnement, agent));
        }
        return out;
    }

    // ---- contrôles ----

    private Callable<Controle> tache(Etape e, Map<String, String> vars) {
        return switch (e.type()) {
            case HTTP -> () -> http(e, vars);
            case K8S_JOB -> () -> k8s(e);
            case SSH, SQL_SCRIPT, EMAIL, MESSAGE, SFTP, FILE_WATCH -> () -> session.execute(st -> connexion(e));
            case AGENT -> () -> session.execute(st -> agent(e));
            default -> null; // SHELL, SUB_CHAIN, GATE, SIMULE : rien d'externe
        };
    }

    private Controle http(Etape e, Map<String, String> vars) {
        long debut = System.nanoTime();
        String cible = "";
        try {
            String rendu = this.rendu.render(e.payload() == null ? "" : e.payload(), vars).trim();
            String url = rendu.startsWith("{") ? json.readTree(rendu).path("url").asText("") : rendu;
            URI uri = URI.create(url);
            String hote = uri.getHost();
            if (hote == null) {
                return fin(e, cible, false, "URL invalide (hôte absent)", debut);
            }
            int port = uri.getPort() > 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            cible = hote + ":" + port;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(hote, port), delaiTcpMs);
            }
            return fin(e, cible, true, "Hôte joignable (DNS et connexion TCP)", debut);
        } catch (UnknownVariableException ex) {
            return fin(e, cible, false, "Variable inconnue : " + ex.getMessage(), debut);
        } catch (Exception ex) {
            return fin(e, cible, false, "Hôte injoignable : " + message(ex), debut);
        }
    }

    private Controle k8s(Etape e) {
        long debut = System.nanoTime();
        K8sJobExecutor ex = kubernetes.getIfAvailable();
        if (ex == null) {
            return fin(e, "Kubernetes", false, "Exécution Kubernetes désactivée (scheduler.k8s.enabled)", debut);
        }
        ConnexionTester.Resultat r = ex.verifierAcces();
        return fin(e, "API Kubernetes", r.ok(), r.message(), debut);
    }

    private Controle connexion(Etape e) {
        long debut = System.nanoTime();
        String nom = "";
        try {
            JsonNode spec = e.payload() == null ? null : json.readTree(e.payload());
            nom = spec == null ? "" : spec.path("connexion").asText("");
            if (nom.isBlank()) {
                return fin(e, "", false, "Aucune connexion désignée dans le payload", debut);
            }
            Connexion c = connexions.utilisablePar(nom, e.environnementId()).orElse(null);
            if (c == null) {
                return fin(e, nom, false, "Connexion « " + nom + " » introuvable ou non utilisable par l'environnement de la chaîne", debut);
            }
            ConnexionTester.Resultat r = testeur.tester(c);
            return fin(e, nom + " (" + c.getType() + ")", r.ok(), r.message(), debut);
        } catch (Exception ex) {
            return fin(e, nom, false, "Vérification impossible : " + message(ex), debut);
        }
    }

    private Controle agent(Etape e) {
        long debut = System.nanoTime();
        if (e.agentId() == null) {
            return fin(e, "", false, "Aucun agent désigné pour ce job", debut);
        }
        return agents.findById(e.agentId())
                .map(a -> {
                    boolean ok = agentService.enLigne(a) && !a.isSuspendu();
                    return fin(e, "agent " + a.getNom(), ok, ok ? "Agent en ligne" : a.isSuspendu() ? "Agent suspendu" : "Agent hors ligne", debut);
                })
                .orElseGet(() -> fin(e, "agent " + e.agentId(), false, "Agent introuvable", debut));
    }

    private static Controle fin(Etape e, String cible, boolean ok, String message, long debutNs) {
        return new Controle(e.ref(), e.nom(), e.type().name(), cible, ok, message, (System.nanoTime() - debutNs) / 1_000_000);
    }

    private static String message(Throwable t) {
        return t == null ? "erreur inconnue" : t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
