package com.homelab.app.scheduler.secrets;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Résolution des références de secrets : variable d'environnement et Secret Kubernetes. */
class SecretProviderTest {

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void envResoutUneVariable() {
        SecretProvider p = new EnvSecretProvider(nom -> "DB_PWD".equals(nom) ? "s3'cret;:\n" : null);
        assertThat(p.resolve("DB_PWD")).isEqualTo("s3'cret;:\n");
    }

    @Test
    void envAbsenteLeveSecretIntrouvable() {
        SecretProvider p = new EnvSecretProvider(nom -> null);
        assertThatThrownBy(() -> p.resolve("DB_PWD"))
                .isInstanceOf(SecretIntrouvableException.class)
                .hasMessage("Secret introuvable : DB_PWD");
    }

    @Test
    void k8sResoutNomSlashCle() {
        SecretProvider p = new K8sSecretProvider(nom -> "db".equals(nom) ? Map.of("pwd", b64("abc é")) : null);
        assertThat(p.resolve("db/pwd")).isEqualTo("abc é");
    }

    @Test
    void k8sSecretOuCleAbsents() {
        SecretProvider p = new K8sSecretProvider(nom -> "db".equals(nom) ? Map.of("pwd", b64("abc")) : null);
        assertThatThrownBy(() -> p.resolve("autre/pwd"))
                .isInstanceOf(SecretIntrouvableException.class).hasMessage("Secret introuvable : autre/pwd");
        assertThatThrownBy(() -> p.resolve("db/absente"))
                .isInstanceOf(SecretIntrouvableException.class).hasMessage("Secret introuvable : db/absente");
    }

    @Test
    void k8sRefMalformee() {
        SecretProvider p = new K8sSecretProvider(nom -> Map.of());
        assertThatThrownBy(() -> p.resolve("sansbarre")).isInstanceOf(IllegalArgumentException.class);
    }
}
