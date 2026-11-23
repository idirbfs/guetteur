package com.homelab.app.execution;

import com.homelab.app.execution.memoire.MagasinMemoire;

class MagasinMemoireTest extends ContratMagasinExecutions {
    @Override
    protected MagasinExecutions magasin() {
        return new MagasinMemoire();
    }
}
