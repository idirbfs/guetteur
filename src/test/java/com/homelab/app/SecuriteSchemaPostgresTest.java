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
        assertThat(versionSecurite.lire()).isEqualTo(0L);
    }
}
