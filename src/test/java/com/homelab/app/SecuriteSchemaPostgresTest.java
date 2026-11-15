package com.homelab.app;

import com.homelab.app.securite.VersionSecuriteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class SecuriteSchemaPostgresTest extends AbstractPostgresTest {

    @Autowired
    VersionSecuriteRepository versionSecurite;

    @Test
    void migrationPasseSurPostgres() {
        // la réconciliation du catalogue au démarrage incrémente la version : on vérifie seulement la lecture
        assertThat(versionSecurite.lire()).isGreaterThanOrEqualTo(0L);
    }
}
