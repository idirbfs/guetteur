package com.homelab.app.scheduler.run;

/** Job et nombre de tentatives d'un run lus AVANT son passage RUNNING (lecture groupée d'un paquet). */
public record AvantDemarrage(Long runId, Long jobId, Integer tentatives) {

    /** Premier essai : seul celui-ci est mesuré pour le SLA de démarrage. */
    public boolean premierEssai() {
        return tentatives == null || tentatives == 0;
    }
}
