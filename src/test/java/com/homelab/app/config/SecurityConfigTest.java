package com.homelab.app.config;

import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sécurité activée sans issuer OIDC : le démarrage doit être refusé. Accepter des jetons sans
 * vérifier leur signature permettrait à n'importe qui de forger un jeton « admin ».
 */
class SecurityConfigTest {

    @Test
    void securiteActiveeSansIssuerRefuseDeDemarrer() {
        SchedulerProperties properties = new SchedulerProperties();
        properties.getSecurity().setEnabled(true);
        properties.getSecurity().setIssuerUri("");

        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("issuer-uri");
    }

    @Test
    void issuerAbsentEstRefuseMemeSiNull() {
        SchedulerProperties properties = new SchedulerProperties();
        properties.getSecurity().setEnabled(true);
        properties.getSecurity().setIssuerUri(null);

        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(properties))
                .isInstanceOf(IllegalStateException.class);
    }
}
