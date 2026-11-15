package com.homelab.app.scheduler.run.executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Exécuteur Kubernetes : lance un Job (batch/v1) dans le namespace
 * configuré et consulte son état à chaque tick.
 * Payload attendu (JSON) :
 * {"image":"busybox:1","command":["/bin/sh","-c"],"args":["echo hello"],"env":{"K":"V"}}
 * (l'image est obligatoire). Le payload est rendu avec les variables du run ({{NOM}}, voir
 * {@link com.homelab.app.scheduler.run.TemplateRenderer}) AVANT son analyse ; variable inconnue :
 * échec du run (code 400).
 */
@Component
@ConditionalOnProperty(name = "scheduler.k8s.enabled", havingValue = "true")
public class K8sJobExecutor extends ExecutorSupport implements RunExecutor {

    public static final Logger LOG = LoggerFactory.getLogger(K8sJobExecutor.class);
    public static final ObjectMapper MAPPER = new ObjectMapper();

    private final KubernetesClient client;
    private final String namespace;
    private final SchedulerProperties properties;
    /** Threads de création des Jobs : le tick ne les attend pas (le CAS PENDING -> RUNNING reste fait dans le tick). */
    private final ExecutorService creations;

    @Autowired
    public K8sJobExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService) {
        this(runState, properties, variableService, new KubernetesClientBuilder().build());
    }

    /** Client Kubernetes fourni (tests : les points d'accès au cluster sont aussi surchargeables). */
    protected K8sJobExecutor(RunStateService runState, SchedulerProperties properties,
                             VariableService variableService, KubernetesClient client) {
        super(runState, variableService);
        this.client = client;
        this.properties = properties;
        this.namespace = properties.getK8s().getNamespace();
        AtomicInteger numero = new AtomicInteger();
        this.creations = Executors.newFixedThreadPool(Math.max(1, properties.getK8s().getDispatchThreads()), r -> {
            Thread t = new Thread(r, "k8s-dispatch-" + numero.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void arreter() {
        creations.shutdown();
    }

    /**
     * Ouvre un watch sur les Jobs lancés par l'ordonnanceur (label {@code app.kubernetes.io/managed-by}) : chaque
     * évènement (hors suppression) est transmis à {@code surJob}. {@code surFermeture} est appelé quand le watch se ferme
     * (erreur, ressource trop ancienne…) : à l'appelant de le rouvrir.
     */
    public AutoCloseable surveillerJobs(java.util.function.Consumer<Job> surJob, java.util.function.Consumer<Throwable> surFermeture) {
        return client.batch().jobs().inNamespace(namespace).withLabel("app.kubernetes.io/managed-by", "app0000-ordonnanceur")
                .watch(new io.fabric8.kubernetes.client.Watcher<Job>() {
                    @Override
                    public void eventReceived(Action action, Job job) {
                        if (action != Action.DELETED && job != null) {
                            surJob.accept(job);
                        }
                    }

                    @Override
                    public void onClose(io.fabric8.kubernetes.client.WatcherException cause) {
                        surFermeture.accept(cause);
                    }

                    @Override
                    public void onClose() {
                        surFermeture.accept(null);
                    }
                });
    }

    /** Exécute une création de Job (point d'accès isolé : les tests l'exécutent dans le thread appelant). */
    protected void executer(Runnable creation) {
        creations.execute(creation);
    }

    /** Création du Job dans le cluster (point d'accès isolé pour les tests). */
    protected void creerJob(Job job) {
        client.batch().jobs().inNamespace(namespace).resource(job).create();
    }

    /** Suppression du Job du cluster ; vrai si quelque chose a été supprimé (point d'accès isolé pour les tests). */
    protected boolean supprimerJob(String jobName) {
        return client.batch().jobs().inNamespace(namespace).withName(jobName).delete().size() > 0;
    }

    /** Lecture d'un Job par son nom (point d'accès isolé pour les tests) ; null s'il n'existe pas. */
    protected Job lireJob(String jobName) {
        return client.batch().jobs().inNamespace(namespace).withName(jobName).get();
    }

    /** Jobs des runs donnés, lus en un seul appel par leur label {@code ordonnanceur/run-id} (point d'accès isolé pour les tests). */
    protected List<Job> listerJobs(List<String> runIds) {
        return client.batch().jobs().inNamespace(namespace)
                .withLabelIn("ordonnanceur/run-id", runIds.toArray(new String[0])).list().getItems();
    }

    /** Jobs lus d'un coup pour la passe en cours, par nom ; null hors passe ou si la lecture groupée a échoué. */
    private Map<String, Job> jobsDeLaPasse;

    @Override
    public void preparerPoll(List<Run> enCours) {
        List<String> ids = enCours.stream()
                .filter(r -> r.getOutputRef() != null && r.getOutputRef().startsWith("k8s-job:"))
                .map(r -> String.valueOf(r.getId())).collect(Collectors.toList());
        jobsDeLaPasse = null;
        if (ids.isEmpty()) {
            return;
        }
        try {
            Map<String, Job> lus = new HashMap<>();
            // par lots : le sélecteur « in (...) » reste de taille raisonnable
            for (int i = 0; i < ids.size(); i += 100) {
                for (Job j : listerJobs(ids.subList(i, Math.min(i + 100, ids.size())))) {
                    lus.put(j.getMetadata().getName(), j);
                }
            }
            jobsDeLaPasse = lus;
        } catch (Exception e) {
            LOG.warn("Lecture groupée des jobs k8s impossible, lecture run par run : {}", e.getMessage());
        }
    }

    @Override
    public void terminerPoll() {
        jobsDeLaPasse = null;
    }

    @Override
    public boolean sondeParPoll() {
        return true;
    }

    /**
     * Vérification avant mise en production : l'API Kubernetes répond et le compte de l'ordonnanceur peut lister les Jobs du
     * namespace de lancement (les droits RBAC sont donc en place). Ne crée rien.
     */
    public com.homelab.app.scheduler.ConnexionTester.Resultat verifierAcces() {
        try {
            // pas de lecture de /version : la bibliothèque cliente ne connaît pas les champs récents (emulationMajor…) des
            // grappes récentes et échoue à la désérialiser ; lister les Jobs prouve l'accès réseau, TLS, authentification et RBAC
            client.batch().v1().jobs().inNamespace(namespace)
                    .list(new io.fabric8.kubernetes.api.model.ListOptionsBuilder().withLimit(1L).build());
            return new com.homelab.app.scheduler.ConnexionTester.Resultat(true,
                    "API Kubernetes joignable, Jobs du namespace « " + namespace + " » accessibles");
        } catch (RuntimeException e) {
            LOG.warn("Vérification de l'accès Kubernetes en échec", e);
            return new com.homelab.app.scheduler.ConnexionTester.Resultat(false, "Kubernetes inaccessible : " + diagnostic(e));
        }
    }

    /**
     * Cause lisible d'une erreur du client Kubernetes : son message générique (« An error has occurred. ») ne dit rien ; on y
     * ajoute le code HTTP et le message du statut renvoyé par l'API, puis la chaîne des causes (TLS, DNS, délai…).
     */
    public static String diagnostic(Throwable t) {
        StringBuilder sb = new StringBuilder();
        if (t instanceof io.fabric8.kubernetes.client.KubernetesClientException k) {
            if (k.getCode() > 0) {
                sb.append("HTTP ").append(k.getCode());
            }
            if (k.getStatus() != null && k.getStatus().getMessage() != null) {
                sb.append(sb.length() > 0 ? " : " : "").append(k.getStatus().getMessage());
            }
        }
        java.util.Set<Throwable> vus = new java.util.HashSet<>();
        for (Throwable c = t; c != null && vus.add(c); c = c.getCause()) {
            String m = c.getMessage();
            String element = c.getClass().getSimpleName() + (m == null || m.isBlank() || m.equals("An error has occurred.") ? "" : " (" + m + ")");
            if (sb.indexOf(element) < 0) {
                sb.append(sb.length() > 0 ? " ← " : "").append(element);
            }
        }
        return sb.length() > 0 ? sb.toString() : "erreur inconnue";
    }

    @Override
    public JobType type() {
        return JobType.K8S_JOB;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            return; // CAS PENDING -> RUNNING perdu : aucun job k8s créé
        }
        // le run est RUNNING (commité) : la création du Job part dans un thread, le tick enchaîne sur les runs suivants
        executer(() -> {
            try {
                creerLeJob(run);
            } catch (RuntimeException e) {
                fail(run, 500, "Création du job k8s impossible : " + e.getMessage());
            }
        });
    }

    /** Rend le payload, crée le Job et enregistre sa référence (exécuté dans un thread de création). */
    private void creerLeJob(Run run) {
        String payload;
        try {
            payload = renderPayload(run);
        } catch (UnknownVariableException e) {
            fail(run, 400, e.getMessage());
            return;
        } catch (RuntimeException e) {
            fail(run, 500, "Résolution des variables impossible : " + e.getMessage());
            return;
        }
        JsonNode spec;
        try {
            spec = MAPPER.readTree(payload == null || payload.isBlank() ? "{}" : payload);
        } catch (Exception e) {
            fail(run, 400, "Payload K8S_JOB invalide (JSON attendu) : " + e.getMessage());
            return;
        }
        String image = spec.hasNonNull("image") ? spec.get("image").asText() : null;
        if (image == null || image.isBlank()) {
            fail(run, 400, "Champ 'image' obligatoire dans le payload du job K8S_JOB");
            return;
        }

        // un nom unique par lancement : une relance de production ou une nouvelle tentative réutilise le même run, et un nom
        // fixe faisait adopter l'ancien Job terminé (succès ou échec immédiat sans exécution)
        String jobName = "sched-run-" + run.getId() + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        try {

            Map<String, String> env = new HashMap<>();
            if (spec.hasNonNull("env") && spec.get("env").isObject()) {
                spec.get("env").fields().forEachRemaining(f -> env.put(f.getKey(), f.getValue().asText()));
            }
            List<io.fabric8.kubernetes.api.model.EnvVar> envVars = env.entrySet().stream()
                    .map(e -> new io.fabric8.kubernetes.api.model.EnvVar(e.getKey(), e.getValue(), null))
                    .collect(Collectors.toList());

            Job job = new JobBuilder()
                    .withNewMetadata()
                    .withName(jobName)
                    .withNamespace(namespace)
                    .addToLabels("app.kubernetes.io/managed-by", "app0000-ordonnanceur")
                    .addToLabels("ordonnanceur/run-id", String.valueOf(run.getId()))
                    .addToLabels("ordonnanceur/job-id", String.valueOf(run.getJob().getId()))
                    .endMetadata()
                    .withNewSpec()
                    .withBackoffLimit(0)
                    .withTtlSecondsAfterFinished(properties.getK8s().getTtlApresFinSecondes() > 0
                            ? properties.getK8s().getTtlApresFinSecondes() : null)
                    .withActiveDeadlineSeconds(deadlineSeconds(run))
                    .withNewTemplate()
                    .withNewSpec()
                    .addNewContainer()
                    .withName("task")
                    .withImage(image)
                    .withCommand(spec.hasNonNull("command")
                            ? toStringList(spec.get("command")) : null)
                    .withArgs(spec.hasNonNull("args")
                            ? toStringList(spec.get("args")) : null)
                    .withEnv(envVars)
                    .endContainer()
                    .withRestartPolicy("Never")
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();

            creerJob(job);
            // la référence DOIT être persistée : le poll la relit depuis la base à chaque tick
            if (!enregistrerReference(run, jobName)) {
                // le run n'est plus RUNNING (abort opérateur, autre instance...) : personne ne suivra ce Job
                supprimerJobOrphelin(run, jobName);
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("already exists")) {
                // 409 : un dispatch antérieur (restart du pod) a déjà créé ce job
                // => on l'adopte au lieu d'échouer
                LOG.warn("Job {} déjà présent (dispatch antérieur), adoption", jobName);
                if (!enregistrerReference(run, jobName)) {
                    supprimerJobOrphelin(run, jobName); // run plus RUNNING : le Job adopté ne sera pas suivi
                }
                return;
            }
            fail(run, 500, "Création du job k8s impossible : " + msg);
            return;
        }
        // pas de fail ici : le job est créé ; le poll s'occupe de son état
    }

    /**
     * Écrit la référence du Job par un UPDATE ciblé (CAS sur RUNNING). Le {@code run} reçu
     * a été lu AVANT le CAS PENDING -> RUNNING : l'enregistrer en entier (save) réécrirait son statut
     * périmé (retour à PENDING) et écraserait toute transition survenue depuis (abort, autre instance).
     *
     * @return faux si le run n'est plus RUNNING (rien n'a été écrit)
     */
    private boolean enregistrerReference(Run run, String jobName) {
        boolean ecrite = referencerSiRunning(run, "k8s-job:" + namespace + "/" + jobName);
        if (!ecrite) {
            LOG.warn("Run {} n'est plus RUNNING : référence du job k8s {} non enregistrée", run.getId(), jobName);
        }
        return ecrite;
    }

    private void supprimerJobOrphelin(Run run, String jobName) {
        try {
            supprimerJob(jobName);
            LOG.warn("Job k8s {} supprimé : le run {} n'est plus RUNNING", jobName, run.getId());
        } catch (Exception e) {
            LOG.warn("Suppression impossible du job k8s orphelin {}", jobName, e);
        }
    }

    @Override
    public boolean poll(Run run) {
        String ref = run.getOutputRef();
        if (ref == null) {
            // RUNNING sans Job référencé : la création est en cours dans un thread ; trop ancienne, elle a été perdue
            // (redémarrage de l'orchestrateur entre le CAS et la création) : le run échoue au lieu d'attendre indéfiniment
            Instant debut = run.getStartedAt();
            long limite = properties.getK8s().getCreationPerdueApresSecondes();
            if (debut != null && Instant.now().isAfter(debut.plusSeconds(limite))) {
                fail(run, 500, "Création du job k8s perdue (aucun Job référencé depuis plus de " + limite + " s)");
                return true;
            }
            return false;
        }
        if (!ref.startsWith("k8s-job:")) {
            return false;
        }
        String jobName = ref.substring("k8s-job:".length()).split("/", 2)[1];
        try {
            Job job = jobsDeLaPasse != null ? jobsDeLaPasse.get(jobName) : null;
            // absent de la lecture groupée (ou pas de lecture groupée) : lecture individuelle, qui reste l'autorité
            if (job == null) {
                job = lireJob(jobName);
            }
            if (job == null) {
                run.setDetails("Job k8s introuvable : " + jobName);
                return false;
            }
            Integer succeeded = job.getStatus() != null ? job.getStatus().getSucceeded() : null;
            Integer failed = job.getStatus() != null ? job.getStatus().getFailed() : null;
            if (succeeded != null && succeeded >= 1) {
                succeed(run, 0, run.getOutputRef(), "Job k8s terminé avec succès");
                return true;
            }
            if (failed != null && failed >= 1) {
                fail(run, 1, "Job k8s en échec");
                return true;
            }
            return false;
        } catch (Exception e) {
            run.setDetails(redactForRun(run, "Consultation du job k8s impossible : " + e.getMessage()));
            return false;
        }
    }

    /** Suppression réelle du Job Kubernetes en cours. */
    @Override
    public boolean abort(Run run) {
        String ref = run.getOutputRef();
        if (ref == null || !ref.startsWith("k8s-job:")) {
            return false;
        }
        String jobName = ref.substring("k8s-job:".length()).split("/", 2)[1];
        try {
            boolean deleted = supprimerJob(jobName);
            if (deleted) {
                LOG.info("Abort réel du job k8s {} du run {}", jobName, run.getId());
            }
            return deleted;
        } catch (Exception e) {
            LOG.warn("Suppression impossible du job k8s {}", jobName, e);
            return false;
        }
    }

    private long deadlineSeconds(Run run) {
        return run.getJob().getTimeoutSeconds() != null ? run.getJob().getTimeoutSeconds().longValue() : 3600L;
    }

    private List<String> toStringList(JsonNode array) {
        List<String> values = new java.util.ArrayList<>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }
}
