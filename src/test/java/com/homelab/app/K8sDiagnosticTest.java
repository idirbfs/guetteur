package com.homelab.app;

import com.homelab.app.scheduler.run.executors.K8sJobExecutor;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;

import static org.assertj.core.api.Assertions.assertThat;

/** Le diagnostic d'une erreur Kubernetes montre la vraie cause, pas le message générique de la bibliothèque. */
class K8sDiagnosticTest {

    @Test
    void causeTlsVisible() {
        KubernetesClientException e = new KubernetesClientException("An error has occurred.",
                new SSLHandshakeException("PKIX path building failed"));
        String d = K8sJobExecutor.diagnostic(e);
        assertThat(d).contains("SSLHandshakeException").contains("PKIX path building failed");
        assertThat(d).doesNotContain("An error has occurred");
    }

    @Test
    void codeEtMessageDuStatutDeLApi() {
        KubernetesClientException e = new KubernetesClientException("x",
                403, new StatusBuilder().withCode(403).withMessage("jobs.batch is forbidden: User cannot list").build());
        String d = K8sJobExecutor.diagnostic(e);
        assertThat(d).startsWith("HTTP 403 : jobs.batch is forbidden");
    }

    @Test
    void erreurSansMessageNiCause() {
        assertThat(K8sJobExecutor.diagnostic(new IllegalStateException())).isEqualTo("IllegalStateException");
    }

    @Test
    void chaineDeCausesSansBoucle() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(K8sJobExecutor.diagnostic(b)).contains("RuntimeException (b)").contains("RuntimeException (a)");
    }
}
