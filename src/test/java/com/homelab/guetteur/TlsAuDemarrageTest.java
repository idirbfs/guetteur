package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.security.Security;
import org.junit.jupiter.api.Test;

class TlsAuDemarrageTest {

    @Test
    void leDemarrageAutoriseLesSuitesAnonymesAvantTouteAutreUtilisationDeTls() {
        GuetteurApplication.preparerTls();
        String interdits = Security.getProperty("jdk.tls.disabledAlgorithms");
        assertFalse(interdits.contains("anon"), interdits);
    }
}
