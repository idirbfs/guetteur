package com.homelab.app.execution;

import com.homelab.app.execution.memoire.MagasinMemoire;
import org.junit.jupiter.api.Test;

class MagasinMemoireAgentsTest extends ContratMagasinAgents {
    @Override
    protected MagasinAgents creer() {
        return new MagasinMemoire();
    }

    @Test
    void nonAcquittementSimule() {
        MagasinMemoire m = new MagasinMemoire();
        m.simulerNonAcquittement(true);
        verifierNonAcquittementAgent(m);
    }
}
