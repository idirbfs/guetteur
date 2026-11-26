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
import java.util.function.LongFunction;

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
    /** Statut d'une fille purgée du magasin, lu dans l'archive (PostgreSQL) ; vide = inconnue. */
    private final LongFunction<Optional<ProductionStatus>> archive;

    @org.springframework.beans.factory.annotation.Autowired
    public ConclusionSousChaines(MagasinExecutions magasin, GardeRedis garde,
                                 com.homelab.app.repository.ProductionRepository productions) {
        this(magasin, garde, id -> productions.findStatusById(id));
    }

    public ConclusionSousChaines(MagasinExecutions magasin, GardeRedis garde, LongFunction<Optional<ProductionStatus>> archive) {
        this.magasin = magasin;
        this.garde = garde;
        this.archive = archive;
    }

    public ConclusionSousChaines(MagasinExecutions magasin, GardeRedis garde) {
        this(magasin, garde, id -> Optional.empty());
    }

    /** Conclut les attendants d'une fille close ; sans effet tant qu'elle tourne. */
    public void conclure(long filleId) {
        Optional<EtatProduction> fille = magasin.production(filleId);
        ProductionStatus statut;
        if (fille.isPresent()) {
            statut = fille.get().statut();
        } else {
            // fille terminée puis purgée du magasin avant la conclusion : son statut final est dans l'archive ; absente de
            // l'archive aussi, elle est introuvable et le parent échoue (jamais d'attente éternelle)
            statut = archive.apply(filleId).orElse(ProductionStatus.ABORTED);
            log.warn("Fille {} absente du magasin : conclusion de ses attendants d'après l'archive ({})", filleId, statut);
        }
        if (statut == ProductionStatus.PENDING || statut == ProductionStatus.RUNNING) {
            return;
        }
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

    /** Filet : conclut les filles closes qui ont encore des attendants, shard par shard (un shard en panne n'arrête pas les autres). */
    public void rejouer() {
        for (int i = 0; i < Math.max(1, magasin.nombreDeShards()); i++) {
            rejouer(i);
        }
    }

    /**
     * Filet pour UN shard : les filles closes de ce shard. Avec plusieurs shards une erreur est journalisée et isolée (ce
     * shard est repris au cycle suivant) ; sans sharding le comportement d'avant est conservé.
     */
    public void rejouer(int shard) {
        if (magasin.nombreDeShards() <= 1) {
            for (long id : magasin.fillesAConclure(FILLES_PAR_CYCLE)) {
                conclure(id);
            }
            return;
        }
        try {
            for (long id : magasin.pourShard(shard).fillesAConclure(FILLES_PAR_CYCLE)) {
                try {
                    conclure(id);
                } catch (RuntimeException e) {
                    log.error("Shard {} : conclusion de la fille {} en échec ({})", shard, id, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.error("Shard {} : lecture des filles à conclure en échec ({}), reprise au cycle suivant", shard, e.toString());
        }
    }
}
