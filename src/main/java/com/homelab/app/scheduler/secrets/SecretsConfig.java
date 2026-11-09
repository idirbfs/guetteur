package com.homelab.app.scheduler.secrets;

import com.homelab.app.scheduler.SchedulerProperties;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Choisit le fournisseur de secrets : {@code scheduler.secrets.provider=env|k8s} (défaut env). */
@Configuration
public class SecretsConfig {

    @Bean(destroyMethod = "")
    public SecretProvider secretProvider(SchedulerProperties properties) {
        String choix = properties.getSecrets().getProvider();
        if ("k8s".equals(choix)) {
            if (!properties.getK8s().isEnabled()) {
                throw new IllegalStateException("scheduler.secrets.provider=k8s exige scheduler.k8s.enabled=true");
            }
            KubernetesClient client = new KubernetesClientBuilder().build();
            String namespace = properties.getK8s().getNamespace();
            return new K8sSecretProvider(nom -> {
                Secret secret = client.secrets().inNamespace(namespace).withName(nom).get();
                return secret == null ? null : secret.getData();
            });
        }
        if ("env".equals(choix)) {
            return new EnvSecretProvider();
        }
        throw new IllegalStateException("scheduler.secrets.provider inconnu (env ou k8s) : " + choix);
    }
}
