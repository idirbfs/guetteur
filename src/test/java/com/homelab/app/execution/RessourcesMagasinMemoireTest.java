package com.homelab.app.execution;

import com.homelab.app.execution.memoire.MagasinMemoire;

class RessourcesMagasinMemoireTest extends ContratRessourcesMagasin {
    @Override
    protected MagasinExecutions magasin() {
        return new MagasinMemoire();
    }
}
