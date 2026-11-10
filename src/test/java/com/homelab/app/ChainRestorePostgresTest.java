package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** Retour arrière sur un vrai PostgreSQL (verrous de ligne, SQL des migrations) : une seule restauration gagne. */
@AutoConfigureMockMvc
class ChainRestorePostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;

    @Test
    void deuxRestaurationsSimultaneesUneSeuleGagne() throws Exception {
        ChainRestoreConcurrencyTest.verifier(mvc, json, applicationRepository, chainRepository, jobRepository,
                stepRepository, versionRepository, auditLogRepository, "RC-PG");
    }
}
