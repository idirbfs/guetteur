package com.homelab.app.execution.moteur;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.MagasinExecutions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Conclusion des runs SUB_CHAIN (mode redis) : la clôture de la production fille conclut chaque run parent qui l'attend, sans
 * sonde. Chaque attendant est (production, run, tentative) : la conclusion passe par {@link GardeRedis} (CAS sur la
 * tentative), donc une tentative périmée est ignorée. {@link #rejouer()} est le filet : une fille close qui a encore des
 * attendants (arrêt entre la clôture et la conclusion) est reprise à chaque cycle ; une conclusion rejouée est sans effet.
 *
 * <p>Fille {@code DONE_OK} : run {@code DONE_OK}. {@code DONE_KO} : échec (les retries du job s'appliquent, la nouvelle
 * tentative reprend la fille). {@code ABORTED} ou {@code SKIPPED} : {@code DONE_KO} sans nouvel essai.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class ConclusionSousChaines {

    private static final Logger log = LoggerFactory.getLogger(ConclusionSousChaines.class);
    private static final int FILLES_PAR_CYCLE = 100;

    private final MagasinExecutions magasin;
    private final GardeRedis garde;

    public ConclusionSousChaines(MagasinExecutions magasin, GardeRedis garde) {
        this.magasin = magasin;
        this.garde = garde;
    }

    /** Conclut les attendants d'une fille close ; sans effet tant qu'elle tourne. */
    public void conclure(long filleId) {
        Optional<EtatProduction> fille = magasin.production(filleId);
        if (fille.isEmpty() || fille.get().statut() == ProductionStatus.PENDING || fille.get().statut() == ProductionStatus.RUNNING) {
            return;
        }
        ProductionStatus statut = fille.get().statut();
        List<Attendant> attendants = magasin.attendants(filleId);
        for (Attendant a : attendants) {
            try {
                conclureUn(filleId, statut, a);
                magasin.retirerAttendant(filleId, a);
            } catch (RuntimeException e) {
                // l'attendant reste inscrit : repris au cycle suivant
                log.error("Fille {} : conclusion du run {} en échec ({})", filleId, a.runId(), e.toString());
            }
        }
    }

    private void conclureUn(long filleId, ProductionStatus statut, Attendant a) {
        Integer tentative = a.tentative();
        switch (statut) {
            case DONE_OK -> garde.terminer(a.runId(), tentative, RunStatus.DONE_OK, 0,
                    "Production fille " + filleId + " terminée OK");
            case DONE_KO -> garde.echouer(a.runId(), tentative, 1, "Production fille " + filleId + " terminée en DONE_KO");
            default -> garde.terminer(a.runId(), tentative, RunStatus.DONE_KO, 1,
                    "Production fille " + filleId + " arrêtée (" + statut + ")");
        }
    }

    /** Filet : conclut les filles closes qui ont encore des attendants. */
    public void rejouer() {
        for (long id : magasin.fillesAConclure(FILLES_PAR_CYCLE)) {
            conclure(id);
        }
    }
}
