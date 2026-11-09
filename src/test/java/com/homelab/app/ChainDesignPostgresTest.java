package com.homelab.app;

import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Sur un vrai PostgreSQL (READ COMMITTED) : deux publications simultanées de la même version,
 * une seule passe. Le CAS en attente du verrou de ligne doit réévaluer sa condition après le commit.
 */
@AutoConfigureMockMvc
class ChainDesignPostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;

    @Test
    void doublePublicationSimultanee() throws Exception {
        ChainDesignGuardTest.verifierDoublePublication(mvc, applicationRepository, chainRepository, "DG-PG-DOUBLE");
    }
}
