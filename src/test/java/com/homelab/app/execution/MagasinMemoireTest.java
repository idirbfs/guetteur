package com.homelab.app.execution;

import com.homelab.app.execution.memoire.MagasinMemoire;
import org.junit.jupiter.api.Test;

class MagasinMemoireTest extends ContratMagasinExecutions {
    @Override
    protected MagasinExecutions magasin() {
        return new MagasinMemoire();
    }

    @Override
    protected void poserChamps(MagasinExecutions m, long productionId, java.util.Map<String, String> production,
                               java.util.Map<Long, java.util.Map<String, String>> runs) {
        ((MagasinMemoire) m).poserChampsDeTest(productionId, production, runs);
    }

    @Test
    void nonAcquittementSimule() {
        MagasinMemoire m = new MagasinMemoire();
        m.simulerNonAcquittement(true);
        verifierNonAcquittement(m);
    }

    @Test
    void nonAcquittementDeLotSimule() {
        MagasinMemoire m = new MagasinMemoire();
        m.simulerNonAcquittement(true);
        verifierNonAcquittementDeLot(m);
    }
}
