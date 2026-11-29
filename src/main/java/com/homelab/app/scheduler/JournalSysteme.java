package com.homelab.app.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Événements du moteur écrits au journal d'exploitation (#266), liste fermée : {@code ABANDON_DERNIER_ESSAI} (un job à
 * nouveaux essais a échoué à sa dernière tentative) et {@code SAUT_PAR_BARRIERE} (production sautée parce qu'un lien vers
 * une autre application n'est pas satisfait). Le moteur ne trace ni ses nouveaux essais ni ses transitions ordinaires.
 * Appelé sur le chemin du moteur : n'échoue jamais (une écriture refusée est seulement journalisée).
 */
@Component
public class JournalSysteme {

    public static final String AUTEUR = "systeme";
    private static final Logger log = LoggerFactory.getLogger(JournalSysteme.class);

    private final AuditService audit;

    public JournalSysteme(AuditService audit) {
        this.audit = audit;
    }

    /** Dernière tentative d'un job qui avait des nouveaux essais : abandon, le run reste DONE_KO. */
    public void abandon(long chaineId, long productionId, long runId, int tentatives) {
        ecrire("ABANDON_DERNIER_ESSAI", "run " + runId, "échec après " + tentatives + " tentative(s)", chaineId, runId,
                productionId);
    }

    public void sautParBarriere(long chaineId, long productionId) {
        ecrire("SAUT_PAR_BARRIERE", "production " + productionId, "lien vers une autre application non satisfait", chaineId,
                null, productionId);
    }

    private void ecrire(String action, String cible, String details, long chaineId, Long runId, long productionId) {
        try {
            audit.record(action, cible, AUTEUR, details, audit.contexteDe("chain " + chaineId),
                    new AuditService.Exploitation(runId, productionId, null, true));
        } catch (RuntimeException e) {
            log.warn("Journal d'exploitation : {} sur {} non écrit ({})", action, cible, e.toString());
        }
    }
}
