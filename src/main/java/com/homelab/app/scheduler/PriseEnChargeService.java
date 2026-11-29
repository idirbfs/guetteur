package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.PriseEnCharge;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.PriseEnChargeRepository;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Prise en charge d'un incident (#266) : une personne au plus par incident (le run), visible de tous et conservée au
 * rechargement. Écritures sérialisées par le verrou de la ligne {@code chain} (ordre habituel : chaîne d'abord) ; chaque
 * changement est écrit au journal (PRISE_EN_CHARGE, RENDRE_LA_MAIN) et annoncé par {@code INCIDENT_UPDATED} après commit.
 * Les droits sont contrôlés par la couche web (PRODUCTION:EXECUTE sur l'application).
 *
 * <p>shortcut: une prise en charge reste en base quand l'incident se résout (ligne minuscule, ignorée hors de la file) ;
 * la purger avec la rétention si la table grossit.
 */
@Service
public class PriseEnChargeService {

    public record Personne(String login, String nom) {
    }

    public record Vue(Personne par, Instant le) {
        public static Vue de(PriseEnCharge p) {
            return new Vue(new Personne(p.getLogin(), p.getNom() != null ? p.getNom() : p.getLogin()), p.getLe());
        }
    }

    private final PriseEnChargeRepository repository;
    private final ChainRepository chaines;
    private final AuditService audit;
    private final PublicateurTempsReel temps;
    private final ClockService clock;

    public PriseEnChargeService(PriseEnChargeRepository repository, ChainRepository chaines, AuditService audit,
                                PublicateurTempsReel temps, ClockService clock) {
        this.repository = repository;
        this.chaines = chaines;
        this.audit = audit;
        this.temps = temps;
        this.clock = clock;
    }

    /**
     * Prend l'incident. Déjà pris par la même personne : rien ne change. Pris par une autre : 409 {@code PRIS_PAR_AUTRE}, sauf
     * {@code forcer} (reprise de la main, écrite au journal avec le nom de l'ancien titulaire).
     */
    @Transactional
    public Vue prendre(long runId, long productionId, Chain chaine, String login, String nom, boolean forcer) {
        chaines.lockById(chaine.getId());
        PriseEnCharge existante = repository.findById(runId).orElse(null);
        if (existante != null && existante.getLogin().equals(login)) {
            return Vue.de(existante);
        }
        if (existante != null && !forcer) {
            throw new ConflictException("Incident déjà pris en charge par " + existante.getLogin(), "PRIS_PAR_AUTRE");
        }
        Instant maintenant = clock.now();
        String details = null;
        if (existante == null) {
            existante = repository.save(new PriseEnCharge(runId, chaine.getId(), chaine.getEnvironmentCode(), login, nom,
                    maintenant));
        } else {
            details = "reprise de la main à " + existante.getLogin();
            existante.reprendre(login, nom, maintenant);
        }
        tracer("PRISE_EN_CHARGE", runId, productionId, chaine, login, details);
        return Vue.de(existante);
    }

    /** Rend la main : seul le titulaire le peut (403 sinon), 404 si personne n'a l'incident. */
    @Transactional
    public void rendre(long runId, long productionId, Chain chaine, String login) {
        chaines.lockById(chaine.getId());
        PriseEnCharge existante = repository.findById(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Personne n'a pris en charge l'incident du run " + runId));
        if (!existante.getLogin().equals(login)) {
            throw new AccessDeniedException("La prise en charge appartient à " + existante.getLogin());
        }
        repository.delete(existante);
        tracer("RENDRE_LA_MAIN", runId, productionId, chaine, login, null);
    }

    private void tracer(String action, long runId, long productionId, Chain chaine, String login, String details) {
        audit.record(action, "run " + runId, login, details,
                new AuditService.Contexte(chaine.getEnvironmentCode(), chaine.getId()),
                AuditService.Exploitation.geste(runId, productionId, null));
        temps.publier(EvenementTempsReel.incident(chaine.getId(), runId, chaine.getEnvironmentCode()));
    }
}
