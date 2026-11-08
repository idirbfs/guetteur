package com.homelab.app.scheduler.run.executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final RunRepository runRepository;

    public K8sJobExecutor(RunStateService runState, SchedulerProperties properties, RunRepository runRepository,
                          VariableService variableService) {
        super(runState, variableService);
        this.client = new KubernetesClientBuilder().build();
        this.namespace = properties.getK8s().getNamespace();
        this.runRepository = runRepository;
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

        String jobName = "sched-run-" + run.getId();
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

            client.batch().jobs().inNamespace(namespace).resource(job).create();
            // la référence DOIT être persistée : le poll la relit depuis la base à chaque tick
            run.setOutputRef("k8s-job:" + namespace + "/" + jobName);
            runRepository.save(run);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("already exists")) {
                // 409 : un dispatch antérieur (restart du pod) a déjà créé ce job
                // => on l'adopte au lieu d'échouer
                LOG.warn("Job {} déjà présent (dispatch antérieur), adoption", jobName);
                run.setOutputRef("k8s-job:" + namespace + "/" + jobName);
                runRepository.save(run);
                return;
            }
            fail(run, 500, "Création du job k8s impossible : " + msg);
            return;
        }
        // pas de fail ici : le job est créé ; le poll s'occupe de son état
    }

    @Override
    public boolean poll(Run run) {
        String ref = run.getOutputRef();
        if (ref == null || !ref.startsWith("k8s-job:")) {
            return false;
        }
        String jobName = ref.substring("k8s-job:".length()).split("/", 2)[1];
        try {
            Job job = client.batch().jobs().inNamespace(namespace).withName(jobName).get();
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
            boolean deleted = client.batch().jobs().inNamespace(namespace).withName(jobName).delete().size() > 0;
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
