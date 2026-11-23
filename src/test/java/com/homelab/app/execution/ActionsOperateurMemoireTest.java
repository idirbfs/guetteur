package com.homelab.app.execution;

import com.homelab.app.execution.memoire.MagasinMemoire;

class ActionsOperateurMemoireTest extends ContratActionsOperateur {
    @Override
    protected MagasinExecutions magasin() {
        return new MagasinMemoire();
    }
}
